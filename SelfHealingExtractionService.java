package com.rikkei.hr.etl.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.rikkei.hr.etl.model.CandidateExtraction;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.prompt.PromptTemplate;
import org.springframework.ai.converter.BeanOutputConverter;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;

/**
 * SelfHealingExtractionService — Triển khai cơ chế Error Feedback Loop.
 *
 * Vấn đề giải quyết:
 *   Khi BeanOutputConverter.convert() ném JsonProcessingException (do LLM hallucination
 *   trả về JSON sai định dạng, thiếu ngoặc nhọn, bọc markdown fence, ...), thay vì
 *   để exception crash luồng xử lý, service tự động:
 *
 *   1. Thu thập thông điệp lỗi từ exception.getMessage()
 *   2. Cộng dồn lỗi vào prompt kế tiếp (error feedback) để LLM tự sửa
 *   3. Gọi lại LLM tối đa maxRetries lần
 *   4. Nếu vượt maxRetries → trả về FALLBACK_DEFAULT, không ném exception
 *
 * ┌─────────────────────────────────────────────────────────────────────────┐
 * │  Error Discrimination:                                                   │
 * │  - JsonProcessingException / IllegalArgumentException → retry           │
 * │  - Network error / LLM unavailable → ném ngay, không retry              │
 * │                                                                         │
 * │  Token Guard:                                                            │
 * │  - Error message bị cắt tối đa 500 ký tự tránh token explosion         │
 * └─────────────────────────────────────────────────────────────────────────┘
 */
@Service
public class SelfHealingExtractionService {

    private static final Logger log =
            LoggerFactory.getLogger(SelfHealingExtractionService.class);

    // ─── Fallback object trả về khi vượt quá maxRetries ──────────────────
    // static final + List.of() đảm bảo immutable và thread-safe
    public static final CandidateExtraction FALLBACK_DEFAULT = new CandidateExtraction(
            "UNKNOWN",  // fullName  — sentinel value để upstream nhận biết fallback
            null,       // phone
            null,       // email
            List.of(),  // skills
            0           // yearsExperience
    );

    // ─── Prompt Template — Lần đầu (chưa có error context) ──────────────

    private static final String INITIAL_PROMPT_TEMPLATE = """
            ### ROLE
            You are a deterministic HR data-extraction API for Rikkei Academy.
            Your sole function is to parse candidate resume text and return structured JSON.
            You are NOT a conversational assistant. Do NOT greet, explain, or apologize.

            ### OBJECTIVE
            Extract the following fields from the resume text provided below:
            - fullName       : Candidate's full name (String)
            - phone          : Phone number as a string (String)
            - email          : Email address (String)
            - skills         : List of technical skills mentioned (List of String)
            - yearsExperience: Total years of professional experience as integer (int)

            ### RESUME TEXT
            {resumeText}

            ### CONSTRAINTS
            1. Output MUST be a single raw JSON object. Nothing else.
            2. Do NOT wrap output in markdown fences (no backticks of any kind).
            3. Do NOT include any text before the opening brace '{'.
            4. Do NOT include any text after the closing brace '}'.
            5. Do NOT hallucinate values. Use null for missing String fields, 0 for missing int.
            6. The response MUST be parseable by Jackson ObjectMapper without pre-processing.

            WRONG:  Sure! Here is the data: ```json{"fullName":"..."}```
            CORRECT: {"fullName":"Nguyen Van A","phone":"0901234567",...}

            ### FORMAT INSTRUCTIONS
            {formatInstructions}
            """;

    // ─── Prompt Template — Lần retry (có error feedback từ lần trước) ────

    private static final String RETRY_PROMPT_TEMPLATE = """
            ### ROLE
            You are a deterministic HR data-extraction API for Rikkei Academy.
            Your sole function is to parse candidate resume text and return structured JSON.
            You are NOT a conversational assistant. Do NOT greet, explain, or apologize.

            ### OBJECTIVE
            Extract the following fields from the resume text provided below:
            - fullName       : Candidate's full name (String)
            - phone          : Phone number as a string (String)
            - email          : Email address (String)
            - skills         : List of technical skills mentioned (List of String)
            - yearsExperience: Total years of professional experience as integer (int)

            ### RESUME TEXT
            {resumeText}

            ### PREVIOUS ERROR — READ CAREFULLY AND FIX
            Your previous JSON response was REJECTED by Jackson ObjectMapper.
            The exact error message(s) were:

            {errorFeedback}

            You MUST analyze these errors and correct your output accordingly.
            Common causes and fixes:
            - Trailing comma after last field:  {"a":"1",}          → {"a":"1"}
            - Missing closing brace:            {"a":"1"             → {"a":"1"}
            - String instead of integer:        "yearsExperience":"4" → "yearsExperience":4
            - Markdown fence wrapping:          ```json{...}```      → {...}
            - Extra text outside braces:        "Here is: {...}"     → {...}
            - null as string:                   "phone":"null"       → "phone":null

            ### CONSTRAINTS
            1. Output MUST be a single raw JSON object. Nothing else.
            2. Do NOT wrap output in markdown fences (no backticks of any kind).
            3. Do NOT include any text before the opening brace '{'.
            4. Do NOT include any text after the closing brace '}'.
            5. Do NOT hallucinate values. Use null for missing String fields, 0 for missing int.
            6. The response MUST be parseable by Jackson ObjectMapper without pre-processing.

            WRONG:  Sure! Here is the data: ```json{"fullName":"..."}```
            CORRECT: {"fullName":"Nguyen Van A","phone":"0901234567",...}

            ### FORMAT INSTRUCTIONS
            {formatInstructions}
            """;

    // ─── Constants ────────────────────────────────────────────────────────

    /** Độ dài tối đa của error message trong prompt — tránh token explosion */
    private static final int MAX_ERROR_MESSAGE_LENGTH = 500;

    // ─── Dependency ───────────────────────────────────────────────────────

    private final ChatModel chatModel;

    public SelfHealingExtractionService(ChatModel chatModel) {
        this.chatModel = chatModel;
    }

    // ─── Public API ───────────────────────────────────────────────────────

    /**
     * Trích xuất thông tin ứng viên từ văn bản thô với cơ chế tự sửa lỗi.
     *
     * Thuật toán (Error Feedback Loop):
     * <pre>
     *   for attempt in [0, maxRetries):
     *     1. Xây dựng prompt:
     *        - attempt == 0: INITIAL_PROMPT (không có error context)
     *        - attempt  > 0: RETRY_PROMPT   (có [PREVIOUS ERROR] từ lần trước)
     *     2. chatModel.call(prompt) → rawJson
     *     3. converter.convert(rawJson):
     *        - Thành công → return result (thoát vòng lặp)
     *        - JsonProcessingException → thu thập lỗi, tăng attempt, tiếp tục
     *        - Lỗi khác (network) → ném ngay, không retry
     *   Sau vòng lặp: return FALLBACK_DEFAULT (không ném exception)
     * </pre>
     *
     * @param rawText    Văn bản CV thô
     * @param maxRetries Số lần thử tối đa (khuyến nghị: 2–3)
     * @return CandidateExtraction đã parse thành công, hoặc {@link #FALLBACK_DEFAULT}
     */
    public CandidateExtraction extractWithRetry(String rawText, int maxRetries) {
        // Khởi tạo converter một lần — tái sử dụng qua tất cả các lần retry
        var converter = new BeanOutputConverter<>(CandidateExtraction.class);
        String formatInstructions = converter.getFormatInstructions();

        // Tích lũy toàn bộ thông điệp lỗi từ các lần retry trước
        // để đưa vào prompt lần tiếp theo (Error Feedback)
        StringBuilder errorFeedback = new StringBuilder();

        for (int attempt = 0; attempt < maxRetries; attempt++) {
            log.info("[SelfHealing] Attempt {}/{} bắt đầu (rawText: {} ký tự)",
                    attempt + 1, maxRetries, rawText.length());

            try {
                // 1. Xây dựng prompt phù hợp với trạng thái hiện tại
                String promptContent = buildPrompt(
                        rawText, formatInstructions, errorFeedback.toString(), attempt
                );

                // 2. Gọi LLM — BLOCKING
                String rawJson = chatModel.call(promptContent);
                log.debug("[SelfHealing] Attempt {} — rawJson:\n{}", attempt + 1, rawJson);

                // 3. Thử parse JSON → Record
                //    Nếu thành công: dừng vòng lặp và trả về kết quả ngay
                CandidateExtraction result = converter.convert(rawJson);
                log.info("[SelfHealing] ✅ Parse thành công ở attempt {}/{}",
                        attempt + 1, maxRetries);
                return result;

            } catch (Exception e) {
                // Phân biệt lỗi parse (→ retry) vs lỗi khác (→ ném ngay)
                if (!isJsonParseError(e)) {
                    log.error("[SelfHealing] ❌ Lỗi không phải parse tại attempt {}: {}",
                            attempt + 1, e.getMessage());
                    throw new RuntimeException(
                            "LLM call thất bại tại attempt " + (attempt + 1), e);
                }

                // Thu thập lỗi để cộng dồn vào prompt retry kế tiếp
                String errorEntry = formatErrorEntry(attempt + 1, e);
                log.warn("[SelfHealing] ⚠ Attempt {}/{} FAILED — {}: {}",
                        attempt + 1, maxRetries,
                        e.getClass().getSimpleName(),
                        e.getMessage());

                if (!errorFeedback.isEmpty()) {
                    errorFeedback.append("\n\n");
                }
                errorFeedback.append(errorEntry);
            }
        }

        // Vượt quá maxRetries — trả về fallback, không ném exception
        // Upstream service nên kiểm tra result.fullName().equals("UNKNOWN")
        // và đưa item vào manual review queue
        log.error("[SelfHealing] ❌ Hết {} lần retry. Trả về FALLBACK_DEFAULT.\n" +
                  "Error history:\n{}", maxRetries, errorFeedback);
        return FALLBACK_DEFAULT;
    }

    // ─── Private Helpers ──────────────────────────────────────────────────

    /**
     * Xây dựng nội dung prompt phù hợp tùy theo số lần thử:
     * - attempt == 0: INITIAL_PROMPT_TEMPLATE (prompt sạch, không có error context)
     * - attempt  > 0: RETRY_PROMPT_TEMPLATE (có [PREVIOUS ERROR] tích lũy)
     */
    private String buildPrompt(String rawText,
                               String formatInstructions,
                               String errorFeedback,
                               int attempt) {
        String templateStr = (attempt == 0)
                ? INITIAL_PROMPT_TEMPLATE
                : RETRY_PROMPT_TEMPLATE;

        var template = new PromptTemplate(templateStr);

        Map<String, Object> vars = (attempt == 0)
                ? Map.of(
                    "resumeText",         rawText,
                    "formatInstructions", formatInstructions)
                : Map.of(
                    "resumeText",         rawText,
                    "errorFeedback",      errorFeedback,
                    "formatInstructions", formatInstructions);

        return template.create(vars).getContents();
    }

    /**
     * Kiểm tra xem exception có phải lỗi parse/convert JSON không.
     *
     * Lý do cần phân biệt:
     *   - JsonProcessingException / IllegalArgumentException: LLM trả JSON sai → retry có ý nghĩa
     *   - Connection timeout / API key invalid: retry sẽ luôn thất bại và tốn chi phí vô ích
     */
    private boolean isJsonParseError(Exception e) {
        return e instanceof JsonProcessingException
                || e instanceof IllegalArgumentException
                || (e.getCause() instanceof JsonProcessingException);
    }

    /**
     * Định dạng một entry lỗi để đưa vào prompt retry.
     *
     * Giới hạn độ dài MAX_ERROR_MESSAGE_LENGTH ký tự để tránh:
     *   - Token explosion khi Jackson stack trace rất dài
     *   - Prompt vượt context window của model
     */
    private String formatErrorEntry(int attemptNumber, Exception e) {
        String rawMessage = (e.getMessage() != null)
                ? e.getMessage()
                : e.getClass().getSimpleName();

        // Cắt bớt nếu message quá dài
        String truncated = rawMessage.length() > MAX_ERROR_MESSAGE_LENGTH
                ? rawMessage.substring(0, MAX_ERROR_MESSAGE_LENGTH) + "... [truncated]"
                : rawMessage;

        return "[Attempt #" + attemptNumber + " Error]\n" + truncated;
    }
}
