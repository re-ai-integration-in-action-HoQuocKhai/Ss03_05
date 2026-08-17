package com.rikkei.hr.etl.model;

import java.util.List;

/**
 * Java Record dùng làm target cho BeanOutputConverter<CandidateExtraction>.
 * Dùng chung cho cả Bài 4 (CandidateETLService) và Bài 5 (SelfHealingExtractionService).
 *
 * Spring AI introspect Record qua reflection để tự sinh JSON Schema.
 */
public record CandidateExtraction(
        String fullName,
        String phone,
        String email,
        List<String> skills,
        int yearsExperience
) {}
