package com.rikkei.academy.hr.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import org.springframework.ai.chat.ChatModel;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.converter.BeanOutputConverter;
import org.springframework.stereotype.Service;

import java.lang.reflect.RecordComponent;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Cơ chế tự sửa lỗi (Self-Healing / Error Feedback Loop).
 * <p>
 * Khi BeanOutputConverter.convert() bị lỗi Jackson (JsonProcessingException),
 * class này gửi lại output sai + thông điệp lỗi chi tiết cho LLM để nó tự
 * nhận diện và chỉnh sửa, lặp lại tối đa maxRetries lần. Nếu vẫn thất bại,
 * trả về Record mặc định (fallback) thay vì ném lỗi làm sập luồng ETL.
 */
@Service
public class SelfHealingExtractionService {

    private static final String BASE_PROMPT = """
            [VAI TRÒ]
            Bạn là bộ trích xuất dữ liệu có độ chính xác tuyệt đối. Chỉ trả về JSON thuần, không lời thoại.

            [DỮ LIỆU GỐC]
            %s

            [RÀNG BUỘC]
            1. CHỈ trả về 1 chuỗi JSON hợp lệ, không bọc ```json, không lời mở đầu/kết luận, không ký tự thừa.
            2. Bắt đầu ngay bằng { và kết thúc ngay bằng }.

            [ĐỊNH DẠNG ĐẦU RA]
            %s

            --- BẮT ĐẦU PHẢN HỒI BẰNG KÝ TỰ { NGAY LẬP TỨC ---
            """;

    /**
     * Phần feedback: nhắc lại output sai + lỗi Jackson, yêu cầu sửa.
     */
    private static final String FEEDBACK_PROMPT = """

            [LẦN THỬ TRƯỚC ĐÃ THẤT BẠI - HÃY SỬA LẠI]
            Output sai của bạn trước đó:
            ----------
            %s
            ----------

            [LỖI PARSE TỪ HỆ THỐNG JACKSON]
            %s

            Khắc phục đúng lỗi trên: CHỈ trả về lại JSON hợp lệ theo schema {formatInstructions},
            tuyệt đối không lặp lại lỗi cũ, không thêm bất kỳ ký tự thừa nào.
            """;

    private final ChatModel chatModel;

    public SelfHealingExtractionService(ChatModel chatModel) {
        this.chatModel = chatModel;
    }

    /**
     * Thử trích xuất với cơ chế retry + error feedback.
     *
     * @param rawText    văn bản nguồn (CV, email, ...)
     * @param type       class của Java Record đích
     * @param maxRetries số lần gọi lại tối đa sau lần thất bại đầu tiên
     * @return Record hợp lệ, hoặc fallback mặc định nếu quá số lần thử
     */
    public <T> T extractWithRetry(String rawText, Class<T> type, int maxRetries) {
        BeanOutputConverter<T> converter = new BeanOutputConverter<>(type);
        String basePrompt = BASE_PROMPT.formatted(rawText, converter.getFormatInstructions());

        List<String> errors = new ArrayList<>();
        String lastOutput = null;

        // Lần 0 = gọi lần đầu; các lần sau = retry (tối đa maxRetries lần feedback)
        for (int attempt = 0; attempt <= maxRetries; attempt++) {
            String prompt = attempt == 0
                    ? basePrompt
                    : basePrompt + FEEDBACK_PROMPT.formatted(lastOutput, String.join(" | ", errors));

            lastOutput = callLlm(prompt);

            try {
                return converter.convert(lastOutput);
            } catch (JsonProcessingException e) {
                errors.add("Lần %d: %s".formatted(attempt + 1, e.getMessage()));
                // không break -> tiếp tục vòng lặp để thử lại
            }
        }

        // Đã hết số lần thử -> trả fallback thay vì ném lỗi
        return createFallback(type);
    }

    private String callLlm(String prompt) {
        return chatModel.call(new Prompt(prompt))
                .getResult()
                .getOutput()
                .getText();
    }

    /**
     * Tạo Record mặc định bằng reflection theo kiểu của từng component:
     * String -> "" | List -> List.of() | số -> 0 | boolean -> false.
     */
    @SuppressWarnings("unchecked")
    private <T> T createFallback(Class<T> type) {
        try {
            RecordComponent[] components = type.getRecordComponents();
            Object[] defaults = new Object[components.length];
            for (int i = 0; i < components.length; i++) {
                Class<?> componentType = components[i].getType();
                if (componentType == String.class) {
                    defaults[i] = "";
                } else if (componentType == List.class) {
                    defaults[i] = List.of();
                } else if (componentType == int.class || componentType == Integer.class) {
                    defaults[i] = 0;
                } else if (componentType == double.class || componentType == Double.class) {
                    defaults[i] = 0.0;
                } else if (componentType == boolean.class || componentType == Boolean.class) {
                    defaults[i] = false;
                } else {
                    defaults[i] = null;
                }
            }
            Class<?>[] paramTypes = Arrays.stream(components)
                    .map(RecordComponent::getType)
                    .toArray(Class[]::new);
            var constructor = type.getDeclaredConstructor(paramTypes);
            constructor.setAccessible(true);
            return (T) constructor.newInstance(defaults);
        } catch (Exception e) {
            throw new IllegalStateException("Không thể tạo fallback cho " + type.getName(), e);
        }
    }
}