package com.rikkei.academy.hr.extraction;

import java.util.List;

/**
 * Ví dụ dùng chung: tái sử dụng CandidateExtraction từ Bài 4 để demo
 * SelfHealingExtractionService.
 */
public record CandidateExtraction(
        String fullName,
        String phone,
        String email,
        List<String> skills,
        double yearsExperience
) {}