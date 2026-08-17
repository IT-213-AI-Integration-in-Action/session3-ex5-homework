package com.rikkei.academy.hr.service;

import com.rikkei.academy.hr.extraction.CandidateExtraction;

/**
 * Demo cách dùng SelfHealingExtractionService trong pipeline ETL.
 */
public class SelfHealingUsageDemo {

    private final SelfHealingExtractionService selfHealingExtractionService;

    public SelfHealingUsageDemo(SelfHealingExtractionService selfHealingExtractionService) {
        this.selfHealingExtractionService = selfHealingExtractionService;
    }

    public CandidateExtraction processResumeSafely(String resumeText) {
        // maxRetries = 3: tối đa 1 lần gọi gốc + 3 lần feedback = 4 lượt LLM
        return selfHealingExtractionService.extractWithRetry(
                resumeText,
                CandidateExtraction.class,
                3);
    }
}