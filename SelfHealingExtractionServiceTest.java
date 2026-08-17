package com.rikkei.hr.etl.service;

import com.rikkei.hr.etl.model.CandidateExtraction;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.ai.chat.model.ChatModel;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/**
 * Unit test cho SelfHealingExtractionService.
 *
 * Sử dụng Mockito để mock ChatModel — không cần LLM thật.
 * AssertJ cho assertion đọc được như ngôn ngữ tự nhiên.
 *
 * Bao phủ 3 kịch bản chính:
 *   1. Happy path: LLM trả đúng JSON ngay lần đầu
 *   2. Retry once: Lần 1 sai, lần 2 đúng
 *   3. All fail: Hết maxRetries → FALLBACK_DEFAULT
 */
@ExtendWith(MockitoExtension.class)
class SelfHealingExtractionServiceTest {

    @Mock
    private ChatModel chatModel;

    private SelfHealingExtractionService service;

    @BeforeEach
    void setUp() {
        service = new SelfHealingExtractionService(chatModel);
    }

    // ─── Kịch bản 1: Happy path ───────────────────────────────────────────

    @Test
    @DisplayName("Kịch bản 1: LLM trả JSON đúng ngay lần đầu — không retry")
    void shouldReturnResultOnFirstAttempt_withoutRetry() {
        // Arrange: LLM trả về JSON hợp lệ ngay lần 1
        when(chatModel.call(anyString())).thenReturn(
                """
                {"fullName":"Nguyen Van A","phone":"0901234567",
                 "email":"a@rikkei.vn","skills":["Java","Spring Boot"],"yearsExperience":3}
                """
        );

        // Act
        CandidateExtraction result = service.extractWithRetry("some CV text", 3);

        // Assert: kết quả đúng
        assertThat(result.fullName()).isEqualTo("Nguyen Van A");
        assertThat(result.email()).isEqualTo("a@rikkei.vn");
        assertThat(result.yearsExperience()).isEqualTo(3);
        assertThat(result.skills()).containsExactly("Java", "Spring Boot");

        // Chỉ gọi LLM đúng 1 lần — không retry
        verify(chatModel, times(1)).call(anyString());
    }

    // ─── Kịch bản 2: Retry 1 lần ─────────────────────────────────────────

    @Test
    @DisplayName("Kịch bản 2: LLM trả JSON lỗi lần 1, đúng lần 2 — tự phục hồi")
    void shouldRetryAndSucceedOnSecondAttempt() {
        // Arrange: Lần 1 → markdown fence (sẽ fail parse), Lần 2 → JSON đúng
        when(chatModel.call(anyString()))
                .thenReturn("```json\n{\"fullName\":\"Tran Thi B\",\"yearsExperience\":\"invalid\"}\n```")
                .thenReturn(
                        """
                        {"fullName":"Tran Thi B","phone":null,
                         "email":"b@rikkei.vn","skills":[],"yearsExperience":1}
                        """
                );

        // Act
        CandidateExtraction result = service.extractWithRetry("some CV text", 3);

        // Assert: kết quả đúng từ lần retry
        assertThat(result.fullName()).isEqualTo("Tran Thi B");
        assertThat(result.email()).isEqualTo("b@rikkei.vn");
        assertThat(result.yearsExperience()).isEqualTo(1);

        // Gọi LLM đúng 2 lần (1 lần fail + 1 lần thành công)
        verify(chatModel, times(2)).call(anyString());
    }

    // ─── Kịch bản 3: Tất cả retry thất bại → FALLBACK ────────────────────

    @Test
    @DisplayName("Kịch bản 3: Hết maxRetries — trả FALLBACK_DEFAULT, không throw exception")
    void shouldReturnFallbackWhenAllRetriesExhausted_withoutThrowingException() {
        // Arrange: LLM luôn trả response không parse được
        when(chatModel.call(anyString()))
                .thenReturn("I cannot extract this resume. Please provide more details.");

        // Act — maxRetries = 3
        CandidateExtraction result = service.extractWithRetry("some ambiguous text", 3);

        // Assert: phải là FALLBACK_DEFAULT, không phải exception
        assertThat(result).isEqualTo(SelfHealingExtractionService.FALLBACK_DEFAULT);
        assertThat(result.fullName()).isEqualTo("UNKNOWN");
        assertThat(result.email()).isNull();
        assertThat(result.phone()).isNull();
        assertThat(result.skills()).isEmpty();
        assertThat(result.yearsExperience()).isZero();

        // Gọi đúng maxRetries lần
        verify(chatModel, times(3)).call(anyString());
    }

    // ─── Kịch bản 4: Retry prompt chứa error feedback ────────────────────

    @Test
    @DisplayName("Kịch bản 4: Prompt retry phải chứa cụm 'PREVIOUS ERROR'")
    void shouldIncludeErrorFeedbackInRetryPrompt() {
        // Arrange: Lần 1 fail, lần 2 thành công — capture prompt của lần 2
        when(chatModel.call(anyString()))
                .thenReturn("{invalid json")  // lần 1: fail
                .thenReturn(
                        """
                        {"fullName":"Le Van C","phone":"0900000000",
                         "email":"c@rikkei.vn","skills":["Python"],"yearsExperience":2}
                        """
                );

        service.extractWithRetry("CV text", 3);

        // Verify: prompt của lần gọi thứ 2 phải chứa "PREVIOUS ERROR"
        verify(chatModel, times(2)).call(argThat(prompt ->
                prompt.contains("PREVIOUS ERROR") &&
                prompt.contains("Attempt #1 Error")
        ));
    }
}
