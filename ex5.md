# Bài 5: Dò lỗi & Đóng gói — Cơ chế tự sửa lỗi (Error Feedback Loop)

## 1. Mã nguồn Java

- `src/main/java/com/rikkei/academy/hr/service/SelfHealingExtractionService.java` — Service chính.
- `src/main/java/com/rikkei/academy/hr/extraction/CandidateExtraction.java` — Record demo.
- `src/main/java/com/rikkei/academy/hr/service/SelfHealingUsageDemo.java` — ví dụ gọi.

### 1.1 Luồng hoạt động (Flow)

```
processResumeSafely(rawText)
        |
        v
extractWithRetry(rawText, CandidateExtraction.class, maxRetries=3)
        |
        +---> attempt 0: call LLM (prompt gốc)
        |          |  output -> BeanOutputConverter.convert()
        |          |     |- SUCCESS -------------> return Record
        |          |     |- JsonProcessingException -> lưu e.getMessage() vào errors[]
        |          v
        +---> attempt 1..3: call LLM (prompt gốc + FEEDBACK: output sai + lỗi Jackson)
        |          |  output -> convert() thử lại
        |          |     |- SUCCESS -------------> return Record
        |          |     |- FAIL -> errors.add(...)
        |          v
        +---> hết maxRetries (4 lượt thất bại)
                   |
                   v
        createFallback(type) -> Record mặc định (không ném lỗi ra ngoài)
```

### 1.2 Vòng lặp retry & feedback (đoạn cốt lõi)

```java
for (int attempt = 0; attempt <= maxRetries; attempt++) {
    String prompt = attempt == 0
            ? basePrompt
            : basePrompt + FEEDBACK_PROMPT.formatted(lastOutput, String.join(" | ", errors));

    lastOutput = callLlm(prompt);

    try {
        return converter.convert(lastOutput);
    } catch (JsonProcessingException e) {
        errors.add("Lần %d: %s".formatted(attempt + 1, e.getMessage()));
    }
}
return createFallback(type);
```

- `convert()` chỉ bắt đúng `JsonProcessingException` (lỗi parse JSON của Jackson).
- `errors` cộng dồn toàn bộ `exception.getMessage()` → mỗi lượt retry LLM thấy **đầy đủ** lịch sử lỗi, tránh lặp lại sai lầm cũ.
- Quá `maxRetries` → `createFallback()` dùng reflection khởi tạo Record với giá trị mặc định (`""`, `[]`, `0`, `false`) → **không sập luồng, không trả 500**.

---

## 2. Phân tích Trade-off

### 2.1 Chi phí token

| Khía cạnh | Phân tích |
|---|---|
| **Tăng token** | Mỗi lượt retry là **một lần gọi LLM mới**. Mỗi lượt lại chứa: prompt gốc + formatInstructions + output sai trước + toàn bộ message lỗi Jackson cộng dồn → chi phí **tăng theo cấp số cộng** với độ dài lịch sử lỗi. |
| **Định lượng** | 1 CV: 1 lượt gốc ≈ 1K token → sau 4 lượt (maxRetries=3) tổng ≈ **6–8K token**, tức chi phí gấp ~3–4x so với chạy bình thường. |
| **Giảm thiểu** | - Giới hạn `maxRetries` (2–3 là hợp lý).<br>- Cắt lịch sử: chỉ giữ **lỗi của lần gần nhất** thay vì cộng dồn hết.<br>- Trước khi retry, sanitize output (strip ```json/fence) — giảm các lỗi parse "ngớ ngẩn" tái diễn vô ích. |

### 2.2 Latency phản hồi API

| Khía cạnh | Phân tích |
|---|---|
| **Tăng latency** | Retry tuần tự → tổng thời gian = **số lượt × thời gian 1 lượt**. LLM trả 15–30s/lượt → worst case 4 lượt = **60–120s**. |
| **Tác động** | - Client phải chờ lâu hơn (cần giữ kết nối / timeout client phải tăng).<br>- Nếu chạy trong request HTTP đồng bộ, có thể chạm timeout của gateway/LB. |
| **Giảm thiểu** | - Chạy retry bất đồng bộ (queue + retry nền), client nhận kết quả qua callback/SSE.<br>- Dùng mô hình nhỏ (7B local) cho lượt retry để rẻ + nhanh hơn.<br>- Chỉ retry khi lỗi **khắc phục được** (thiếu ngoặc, sai trường) — không retry lỗi mang tính hallucination liên tục. |

### 2.3 Độ tin cậy (Reliability)

| Khía cạnh | Phân tích |
|---|---|
| **Ưu điểm** | - Tỷ lệ parse thành công tăng rõ rệt: feedback + message lỗi Jackson cho mô hình "con đường" để sửa → giảm fail, giảm 500.<br>- Fallback đảm bảo hệ thống **không bao giờ crash** khi LLM bướng bỉnh — pipeline ETL luôn chạy tiếp.<br>- Log `errors` hữu ích để giám sát chất lượng LLM (tỷ lệ hallucination). |
| **Nhược điểm / rủi ro** | - **Feedback loop rỗng**: nếu mô hình cứ lặp lại cùng output sai → đốt token vô ích (cần ngưỡng lặp: nếu output trùng output cũ, dừng sớm).<br>- **Fallback ghi data rác**: Record mặc định vẫn có thể bị **lưu vào DB** (nếu không đánh dấu) → làm nhiễm dữ liệu. Nên đánh dấu fallback để tầng validation/load từ chối hoặc chuyển sang hàng đợi "cần xử lý thủ công".<br>- Không đảm bảo tuyệt đối 100%: với mô hình nhỏ, tỷ lệ lỗi tái diễn vẫn còn (cần benchmark). |

### 2.4 Bảng tổng hợp

| Tiêu chí | Ảnh hưởng của Self-Healing | Mức độ |
|---|---|---|
| Chi phí token | Nhân lên ~(maxRetries+1) lần | ⚠️ Trung bình-cao |
| Latency | Nhân lên ~(maxRetries+1) lần | ⚠️ Cao (worst case) |
| Độ tin cậy / uptime | Không còn 500, luôn có kết quả | ✅ Tốt |
| Chất lượng dữ liệu | Rủi ro fallback = data mặc định | ⚠️ Cần đánh dấu fallback |

### 2.5 Kết luận khuyến nghị

- **Nên dùng** self-healing cho các tác vụ ETL **không tức thời** (nhập CV, email) với `maxRetries` thấp (2–3).
- **Không dùng** cho API đòi hỏi latency thấp (chat trực tiếp) — ở đó xử lý lỗi parse tại client là đủ.
- Luôn **đánh dấu fallback** (`CandidateExtraction` fallback được so sánh bằng sentinel field hoặc đưa vào bảng `extraction_errors` để xử lý thủ công), tránh lưu rác xuống DB.