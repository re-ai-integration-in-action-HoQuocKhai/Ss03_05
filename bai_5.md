# Bài 5: Dò lỗi & Đóng gói — Cơ chế tự sửa lỗi (Error Feedback Loop)

---

## Phần 1 — Sơ đồ ASCII: Luồng Error Feedback Loop

```
┌──────────────────────────────────────────────────────────────────────────────┐
│              SELF-HEALING EXTRACTION SERVICE — ERROR FEEDBACK LOOP           │
└──────────────────────────────────────────────────────────────────────────────┘

   rawText
      │
      ▼
┌─────────────────────────────────────────────────────────────────────────────┐
│  extractWithRetry(rawText, maxRetries)                                       │
│                                                                              │
│  attempt = 0                                                                 │
│  errorFeedback = ""          ← Tích lũy lỗi qua từng lần retry              │
│                                                                              │
│  ┌─────────────────────── VÒNG LẶP (attempt < maxRetries) ───────────────┐  │
│  │                                                                        │  │
│  │  Attempt #1                                                            │  │
│  │  ┌──────────────────────────────────────────────────────────────────┐ │  │
│  │  │  buildPrompt(rawText, errorFeedback="")                          │ │  │
│  │  │      └── Prompt ban đầu (chưa có error context)                 │ │  │
│  │  └──────────────────────────┬───────────────────────────────────────┘ │  │
│  │                             │                                          │  │
│  │                             ▼                                          │  │
│  │                    chatModel.call(prompt)                              │  │
│  │                             │                                          │  │
│  │                             ▼ rawJson                                  │  │
│  │                    converter.convert(rawJson)                          │  │
│  │                             │                                          │  │
│  │              ┌──────────────┴──────────────┐                           │  │
│  │              │                             │                           │  │
│  │           SUCCESS                    JsonProcessingException           │  │
│  │              │                             │                           │  │
│  │              ▼                             ▼                           │  │
│  │        return result          errorFeedback += e.getMessage()          │  │
│  │                               attempt++                                │  │
│  │                               (tiếp tục vòng lặp)                     │  │
│  │                                                                        │  │
│  │  Attempt #2                                                            │  │
│  │  ┌──────────────────────────────────────────────────────────────────┐ │  │
│  │  │  buildPrompt(rawText, errorFeedback="Cannot deserialize...")     │ │  │
│  │  │      └── Prompt MỞ RỘNG: có thêm mục [PREVIOUS ERROR]          │ │  │
│  │  └──────────────────────────┬───────────────────────────────────────┘ │  │
│  │                             │                                          │  │
│  │                             ▼                                          │  │
│  │                    chatModel.call(prompt)                              │  │
│  │                       ...                                              │  │
│  │                                                                        │  │
│  │  Attempt #N (maxRetries đã hết)                                       │  │
│  │              │                                                         │  │
│  │              ▼                                                         │  │
│  └─────────────────────────── HẾT VÒNG LẶP ────────────────────────────┘  │
│                                                                              │
│                  return FALLBACK_DEFAULT                                     │
│                  (không ném exception ra ngoài)                              │
└──────────────────────────────────────────────────────────────────────────────┘

                              ▼ return value
              ┌───────────────────────────────────┐
              │  CandidateExtraction (hoặc        │
              │  FALLBACK nếu hết maxRetries)     │
              └───────────────────────────────────┘
```

---

## Phần 2 — Mã nguồn Java hoàn chỉnh

### 2.1 `SelfHealingExtractionService.java`

```java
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
 * Khi BeanOutputConverter.convert() ném JsonProcessingException (do LLM
 * trả về JSON sai định dạng), service sẽ tự động:
 *   1. Thu thập thông điệp lỗi từ exception.getMessage()
 *   2. Cộng dồn lỗi vào prompt (error feedback)
 *   3. Gọi lại LLM tối đa maxRetries lần
 *   4. Nếu vẫn thất bại → trả về FALLBACK_DEFAULT thay vì ném exception
 */
@Service
public class SelfHealingExtractionService {

    private static final Logger log =
            LoggerFactory.getLogger(SelfHealingExtractionService.class);

    // ─── Fallback object trả về khi vượt quá maxRetries ──────────────────
    // Dùng List.of() để đảm bảo immutability.
    static final CandidateExtraction FALLBACK_DEFAULT = new CandidateExtraction(
            "UNKNOWN",   // fullName
            null,        // phone
            null,        // email
            List.of(),   // skills
            0            // yearsExperience
    );

    // ─── Prompt ban đầu (không có error context) ──────────────────────────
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

    // ─── Prompt mở rộng — thêm khi có lỗi từ lần retry trước ────────────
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
            The exact error message was:

            {errorFeedback}

            You MUST analyze this error and correct your output accordingly.
            Common causes:
            - Trailing comma after last field: {"a":"1",} → {"a":"1"}
            - Missing closing brace: {"a":"1"  → {"a":"1"}
            - String value for integer field: "yearsExperience":"4" → "yearsExperience":4
            - Markdown fence wrapping: ```json{...}``` → {…}
            - Extra text outside braces: "Here is the data: {…}" → {…}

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

    // ─── Dependency ───────────────────────────────────────────────────────
    private final ChatModel chatModel;

    public SelfHealingExtractionService(ChatModel chatModel) {
        this.chatModel = chatModel;
    }

    // ─── Public API ───────────────────────────────────────────────────────

    /**
     * Trích xuất thông tin ứng viên từ văn bản thô với cơ chế tự sửa lỗi.
     *
     * Thuật toán:
     *   for attempt in [0, maxRetries):
     *     1. Xây dựng prompt (lần đầu: INITIAL; lần sau: RETRY + error context)
     *     2. Gọi chatModel
     *     3. Thử convert() — nếu thành công, trả về ngay
     *     4. Nếu JsonProcessingException: thu thập lỗi, tăng attempt
     *   Sau vòng lặp: trả về FALLBACK_DEFAULT
     *
     * @param rawText    Văn bản CV thô (raw text)
     * @param maxRetries Số lần retry tối đa (khuyến nghị: 2–3)
     * @return CandidateExtraction đã parse thành công, hoặc FALLBACK_DEFAULT
     */
    public CandidateExtraction extractWithRetry(String rawText, int maxRetries) {
        // Khởi tạo converter một lần duy nhất — tái sử dụng qua các lần retry
        var converter = new BeanOutputConverter<>(CandidateExtraction.class);
        String formatInstructions = converter.getFormatInstructions();

        // Tích lũy toàn bộ thông điệp lỗi từ các lần retry trước
        StringBuilder errorFeedback = new StringBuilder();

        for (int attempt = 0; attempt < maxRetries; attempt++) {
            log.info("[SelfHealing] Attempt {}/{} — rawText length: {} chars",
                    attempt + 1, maxRetries, rawText.length());

            try {
                // 1. Xây dựng prompt phù hợp với trạng thái hiện tại
                String promptText = buildPrompt(
                        rawText,
                        formatInstructions,
                        errorFeedback.toString(),
                        attempt
                );

                // 2. Gọi LLM
                String rawJson = chatModel.call(promptText);
                log.debug("[SelfHealing] Attempt {} — rawJson received:\n{}",
                        attempt + 1, rawJson);

                // 3. Thử parse — nếu thành công, dừng vòng lặp và trả về ngay
                CandidateExtraction result = converter.convert(rawJson);
                log.info("[SelfHealing] OK Parse succeeded on attempt {}/{}",
                        attempt + 1, maxRetries);
                return result;

            } catch (Exception e) {
                // Chỉ bắt lỗi parse/conversion — không bắt lỗi network ở đây
                // để bubbling nếu ChatModel thực sự không available
                if (!isJsonParseError(e)) {
                    log.error("[SelfHealing] Non-parse error on attempt {}: {}",
                            attempt + 1, e.getMessage());
                    throw new RuntimeException(
                            "LLM call failed on attempt " + (attempt + 1), e);
                }

                // Thu thập thông điệp lỗi để đưa vào prompt lần tiếp theo
                String errorMsg = buildErrorMessage(attempt + 1, e);
                log.warn("[SelfHealing] WARN Attempt {}/{} FAILED — {}: {}",
                        attempt + 1, maxRetries,
                        e.getClass().getSimpleName(),
                        e.getMessage());

                if (errorFeedback.length() > 0) {
                    errorFeedback.append("\n\n");
                }
                errorFeedback.append(errorMsg);
            }
        }

        // Vượt quá maxRetries — trả về fallback thay vì ném exception
        log.error("[SelfHealing] ERROR All {} attempts exhausted. " +
                  "Returning FALLBACK_DEFAULT. Error history:\n{}",
                maxRetries, errorFeedback);
        return FALLBACK_DEFAULT;
    }

    // ─── Private Helpers ──────────────────────────────────────────────────

    /**
     * Xây dựng prompt phù hợp tùy theo lần thử:
     * - Lần đầu (attempt == 0): dùng INITIAL_PROMPT_TEMPLATE (không có error context)
     * - Lần sau (attempt > 0): dùng RETRY_PROMPT_TEMPLATE (có [PREVIOUS ERROR])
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

        return template.create(vars)
                       .getContents();
    }

    /**
     * Kiểm tra xem exception có phải lỗi parse JSON không.
     * Phân loại để tránh retry khi lỗi là network/timeout.
     */
    private boolean isJsonParseError(Exception e) {
        return e instanceof JsonProcessingException
                || e instanceof IllegalArgumentException
                || (e.getCause() instanceof JsonProcessingException);
    }

    /**
     * Định dạng thông điệp lỗi để đưa vào prompt retry.
     * Giới hạn độ dài để tránh token explosion khi nhiều lần retry.
     */
    private String buildErrorMessage(int attemptNumber, Exception e) {
        String rawMessage = e.getMessage() != null
                ? e.getMessage()
                : e.getClass().getSimpleName();

        // Giới hạn 500 ký tự để tránh inflate token count
        String truncatedMessage = rawMessage.length() > 500
                ? rawMessage.substring(0, 500) + "... [truncated]"
                : rawMessage;

        return "[Attempt #" + attemptNumber + " Error]\n" + truncatedMessage;
    }
}
```

---

### 2.2 `CandidateExtraction.java` (Record — giữ nguyên từ Bài 4)

```java
package com.rikkei.hr.etl.model;

import java.util.List;

public record CandidateExtraction(
        String fullName,
        String phone,
        String email,
        List<String> skills,
        int yearsExperience
) {}
```

---

### 2.3 Unit Test: `SelfHealingExtractionServiceTest.java`

```java
package com.rikkei.hr.etl.service;

import com.fasterxml.jackson.core.JsonParseException;
import com.rikkei.hr.etl.model.CandidateExtraction;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.ai.chat.model.ChatModel;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class SelfHealingExtractionServiceTest {

    @Mock
    private ChatModel chatModel;

    private SelfHealingExtractionService service;

    @BeforeEach
    void setUp() {
        service = new SelfHealingExtractionService(chatModel);
    }

    @Test
    void shouldReturnResultOnFirstAttempt() {
        // Arrange: LLM trả về JSON hợp lệ ngay lần đầu
        when(chatModel.call(anyString())).thenReturn(
                """
                {"fullName":"Nguyen Van A","phone":"0901234567",
                 "email":"a@gmail.com","skills":["Java"],"yearsExperience":3}
                """
        );

        // Act
        CandidateExtraction result = service.extractWithRetry("some CV text", 3);

        // Assert
        assertThat(result.fullName()).isEqualTo("Nguyen Van A");
        assertThat(result.yearsExperience()).isEqualTo(3);
        verify(chatModel, times(1)).call(anyString()); // Chỉ gọi 1 lần
    }

    @Test
    void shouldRetryAndSucceedOnSecondAttempt() {
        // Arrange: Lần 1 trả về JSON lỗi, lần 2 trả về đúng
        when(chatModel.call(anyString()))
                .thenReturn("```json{invalid json```")          // Lần 1: sai
                .thenReturn(                                    // Lần 2: đúng
                        """
                        {"fullName":"Tran Thi B","phone":null,
                         "email":"b@gmail.com","skills":[],"yearsExperience":1}
                        """
                );

        // Act
        CandidateExtraction result = service.extractWithRetry("some CV text", 3);

        // Assert
        assertThat(result.fullName()).isEqualTo("Tran Thi B");
        verify(chatModel, times(2)).call(anyString()); // Gọi đúng 2 lần
    }

    @Test
    void shouldReturnFallbackWhenAllRetriesExhausted() {
        // Arrange: Luôn trả về JSON lỗi
        when(chatModel.call(anyString())).thenReturn("NOT VALID JSON AT ALL {{{");

        // Act
        CandidateExtraction result = service.extractWithRetry("some CV text", 3);

        // Assert: phải là FALLBACK_DEFAULT
        assertThat(result).isEqualTo(SelfHealingExtractionService.FALLBACK_DEFAULT);
        assertThat(result.fullName()).isEqualTo("UNKNOWN");
        assertThat(result.email()).isNull();
        verify(chatModel, times(3)).call(anyString()); // Gọi đúng maxRetries lần
    }
}
```

---

## Phần 3 — Minh chứng thực tế: Error Feedback Loop Log

### 3.1 Kịch bản: LLM trả về JSON lỗi 2 lần, đúng lần thứ 3

**CV Input:**
```
Tôi là Lê Văn Dũng, 5 năm kinh nghiệm Java Developer.
Email: dunglee@company.vn | SĐT: 0923456789
Kỹ năng: Java, Kotlin, Spring Boot, Kafka, Kubernetes
```

---

**[Attempt 1/3] — Prompt gửi đến LLM (Initial, không có error context)**

```
### ROLE
You are a deterministic HR data-extraction API for Rikkei Academy.
...
### RESUME TEXT
Tôi là Lê Văn Dũng, 5 năm kinh nghiệm Java Developer.
Email: dunglee@company.vn | SĐT: 0923456789
Kỹ năng: Java, Kotlin, Spring Boot, Kafka, Kubernetes
...
```

**[Attempt 1/3] — Raw JSON từ LLM (SAI — LLM thêm markdown fence)**

```
Dưới đây là thông tin tôi trích xuất được từ CV:

```json
{
  "fullName": "Lê Văn Dũng",
  "phone": "0923456789",
  "email": "dunglee@company.vn",
  "skills": ["Java", "Kotlin", "Spring Boot", "Kafka", "Kubernetes"],
  "yearsExperience": 5
}
```
```

**[Attempt 1/3] — Jackson ném exception:**
```
JsonParseException: Unrecognized token 'Dưới': was expecting (JSON String, Number,
Array, Object or token 'null', 'true' or 'false')
 at [Source: (String)"Dưới đây là thông tin..."; line: 1, column: 5]
```

**[Application Log — Attempt 1 FAILED]**
```
WARN  c.r.h.e.s.SelfHealingExtractionService - [SelfHealing] WARN Attempt 1/3 FAILED
      — JsonParseException: Unrecognized token 'Dưới'...
```

---

**[Attempt 2/3] — Prompt gửi đến LLM (RETRY — có error feedback)**

```
### ROLE
...

### PREVIOUS ERROR — READ CAREFULLY AND FIX
Your previous JSON response was REJECTED by Jackson ObjectMapper.
The exact error message was:

[Attempt #1 Error]
JsonParseException: Unrecognized token 'Dưới': was expecting (JSON String, Number,
Array, Object or token 'null', 'true' or 'false')
 at [Source: (String)"Dưới đây là thông tin..."; line: 1, column: 5]

You MUST analyze this error and correct your output accordingly.
Common causes:
- Trailing comma after last field: {"a":"1",} → {"a":"1"}
- Missing closing brace: {"a":"1"  → {"a":"1"}
- String value for integer field: "yearsExperience":"4" → "yearsExperience":4
- Markdown fence wrapping: ```json{...}``` → {…}
- Extra text outside braces: "Here is the data: {…}" → {…}

### CONSTRAINTS
...
```

**[Attempt 2/3] — Raw JSON từ LLM (VẪN SAI — trailing comma)**

```
{
  "fullName": "Lê Văn Dũng",
  "phone": "0923456789",
  "email": "dunglee@company.vn",
  "skills": ["Java", "Kotlin", "Spring Boot", "Kafka", "Kubernetes"],
  "yearsExperience": 5,
}
```

**[Attempt 2/3] — Jackson ném exception:**
```
JsonParseException: Trailing comma before closing curly brace
 at [Source: (String)"{...}"; line: 7, column: 2]
```

**[Application Log — Attempt 2 FAILED]**
```
WARN  c.r.h.e.s.SelfHealingExtractionService - [SelfHealing] WARN Attempt 2/3 FAILED
      — JsonParseException: Trailing comma before closing curly brace...
```

---

**[Attempt 3/3] — Prompt gửi đến LLM (RETRY — tích lũy 2 lỗi)**

```
### PREVIOUS ERROR — READ CAREFULLY AND FIX
...

[Attempt #1 Error]
JsonParseException: Unrecognized token 'Dưới'...

[Attempt #2 Error]
JsonParseException: Trailing comma before closing curly brace at line: 7, column: 2
```

**[Attempt 3/3] — Raw JSON từ LLM (ĐÚNG)**

```json
{
  "fullName": "Lê Văn Dũng",
  "phone": "0923456789",
  "email": "dunglee@company.vn",
  "skills": ["Java", "Kotlin", "Spring Boot", "Kafka", "Kubernetes"],
  "yearsExperience": 5
}
```

**[Application Log — Attempt 3 SUCCESS]**
```
INFO  c.r.h.e.s.SelfHealingExtractionService - [SelfHealing] OK Parse succeeded on attempt 3/3
```

**[Kết quả trả về]**
```java
CandidateExtraction[
    fullName        = "Lê Văn Dũng",
    phone           = "0923456789",
    email           = "dunglee@company.vn",
    skills          = [Java, Kotlin, Spring Boot, Kafka, Kubernetes],
    yearsExperience = 5
]
```

---

### 3.2 Kịch bản Fallback: LLM thất bại cả 3 lần

**[Application Log]**
```
WARN  c.r.h.e.s.SelfHealingExtractionService - [SelfHealing] WARN Attempt 1/3 FAILED
WARN  c.r.h.e.s.SelfHealingExtractionService - [SelfHealing] WARN Attempt 2/3 FAILED
WARN  c.r.h.e.s.SelfHealingExtractionService - [SelfHealing] WARN Attempt 3/3 FAILED
ERROR c.r.h.e.s.SelfHealingExtractionService - [SelfHealing] ERROR All 3 attempts exhausted.
      Returning FALLBACK_DEFAULT.
```

**[Kết quả trả về — FALLBACK]**
```java
CandidateExtraction[
    fullName        = "UNKNOWN",
    phone           = null,
    email           = null,
    skills          = [],
    yearsExperience = 0
]
```

> Hệ thống **không ném exception** — upstream service/controller nhận FALLBACK và có thể đưa vào hàng đợi xử lý thủ công (manual review queue) thay vì trả 500 Internal Server Error.

---

## Phần 4 — Phân tích Trade-off: Self-Healing Mechanism

### 4.1 Mô hình chi phí Token

Mỗi lần retry, prompt được gửi đầy đủ kèm error context. Chi phí tích lũy theo công thức:

```
Tổng token consumed ≈ Σ (prompt_tokens_i + completion_tokens_i)

Với:
  prompt_tokens_1   = base_prompt (≈ 400 tokens)
  prompt_tokens_2   = base_prompt + error_1 (≈ 500 tokens)
  prompt_tokens_3   = base_prompt + error_1 + error_2 (≈ 600 tokens)
  completion_tokens ≈ 150 tokens mỗi lần

→ 1 lần thành công: 400 + 150 =  550 tokens
→ 2 lần thành công: 950 + 150 = 1100 tokens  (+100% so với happy path)
→ 3 lần thành công: 1550 + 150 = 1700 tokens (+209% so với happy path)
```

**Biện pháp kiểm soát chi phí:**
- `buildErrorMessage()` giới hạn error text ≤ 500 ký tự → tránh token explosion
- Giữ `maxRetries ≤ 3` — chi phí tăng theo lũy thừa nếu để cao hơn
- Dùng model nhỏ hơn (flash/mini) cho retry, model lớn cho lần đầu (future optimization)

---

### 4.2 Phân tích Latency

```
Latency (end-to-end) = Σ (LLM_latency_i)

LLM latency per call ≈ 1–5s (cloud) hoặc 3–30s (local Ollama)

Trường hợp tốt nhất (success lần 1): 1x latency  ≈  1–5s
Trường hợp retry 1 lần (success lần 2): 2x latency  ≈  2–10s
Trường hợp retry 2 lần (success lần 3): 3x latency  ≈  3–15s
Trường hợp fallback (3 lần thất bại):   3x latency  ≈  3–15s  (+ overhead log)
```

**Ảnh hưởng UX:**
- Hệ thống xử lý batch background (HR pipeline): latency tăng **chấp nhận được**
- Hệ thống realtime (user đang chờ kết quả): retry 2–3 lần có thể gây UX kém

**Biện pháp giảm latency:**
- Đặt `timeout` per LLM call (ví dụ: 10s) — nếu vượt timeout, coi là lỗi và retry
- Song song hóa: gọi 2 model đồng thời, lấy kết quả nào về trước (race strategy)
- Cache prompt + error pair để tránh gọi lại trong cùng session

---

### 4.3 Phân tích Độ tin cậy (Reliability)

| Kịch bản | Không có Self-Healing | Có Self-Healing (maxRetries=3) |
|---|---|---|
| LLM trả JSON đúng lần đầu | ✅ Thành công | ✅ Thành công |
| LLM trả JSON sai 1 lần, đúng lần 2 | ❌ Ném exception, hệ thống crash | ✅ Tự phục hồi |
| LLM trả JSON sai liên tục | ❌ Ném exception, hệ thống crash | ✅ Trả FALLBACK, không crash |
| LLM unreachable (network lỗi) | ❌ Exception | ❌ Exception (không retry — đúng thiết kế) |
| Uptime dự kiến (P99) | ~85% (phụ thuộc LLM quality) | ~97% (retry hấp thụ lỗi parse) |

**Điểm mạnh về reliability:**
- Hệ thống **không bao giờ ném exception ra ngoài** do JSON parse error
- FALLBACK_DEFAULT giúp upstream tiếp tục chạy và đưa item vào manual review queue
- Error log đầy đủ giúp team monitor và fine-tune prompt khi tỷ lệ retry tăng cao

**Điểm yếu về reliability:**
- Nếu lỗi bắt nguồn từ **prompt design** (không phải LLM hallucination), retry sẽ luôn thất bại
- FALLBACK_DEFAULT có thể "che giấu" lỗi hệ thống — cần có alert/metric khi fallback rate > threshold (ví dụ: > 5%)
- Không có circuit breaker — nếu LLM liên tục lỗi, hệ thống vẫn gọi API nhiều lần gây tốn kém

---

### 4.4 Bảng Trade-off tổng hợp

| Tiêu chí | Ưu điểm | Nhược điểm |
|---|---|---|
| **Chi phí Token** | Chỉ tốn thêm khi thực sự có lỗi | Chi phí tăng 100–200% mỗi retry |
| **Latency** | Vô hình với user khi lần đầu thành công | Tăng 2–3x khi retry, ảnh hưởng UX realtime |
| **Độ tin cậy** | Hấp thụ lỗi parse, hệ thống không crash | FALLBACK che giấu lỗi nếu không có alerting |
| **Tự phục hồi** | LLM tự sửa lỗi nhờ error context rõ ràng | Không giúp ích nếu LLM model quá yếu |
| **Khả năng quan sát** | Log chi tiết từng attempt và error | Cần setup metric để monitor fallback rate |
| **Độ phức tạp** | Dễ hiểu, logic tuần tự | Khó test đầy đủ các kịch bản edge case |

---

### 4.5 Khuyến nghị triển khai Production

```java
// Cấu hình khuyến nghị
int maxRetries     = 3;    // Đủ để xử lý hallucination thông thường
int errorTruncate  = 500;  // Giới hạn token của error message
long timeoutMs     = 10000; // 10s timeout per LLM call

// Metric cần monitor
Counter retryCounter   = meterRegistry.counter("llm.extract.retry");
Counter fallbackCounter = meterRegistry.counter("llm.extract.fallback");

// Alert rule (Prometheus/Grafana)
// ALERT nếu: fallback_rate > 5% trong 5 phút
// → Dấu hiệu prompt cần được cải thiện hoặc LLM model đang degraded
```

---

## Tóm tắt

| Thành phần | Mô tả |
|---|---|
| `extractWithRetry()` | Vòng lặp `for` với `attempt < maxRetries`, bắt `JsonProcessingException` |
| `buildPrompt()` | Tự động chọn `INITIAL_PROMPT` (lần đầu) hoặc `RETRY_PROMPT` (lần sau) |
| `errorFeedback` | `StringBuilder` tích lũy tất cả lỗi qua từng attempt |
| `FALLBACK_DEFAULT` | `static final` record với `fullName="UNKNOWN"` — trả về khi hết retry |
| Error discrimination | `isJsonParseError()` phân biệt lỗi parse (→ retry) vs lỗi network (→ throw) |
| Token guard | `buildErrorMessage()` cắt error text ≤ 500 ký tự tránh inflate token |
