package com.example.paintquality.hmi;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 调用本地 Python RapidOCR 服务（PP-OCR 开源模型，离线运行、无调用费用）。
 *
 * <p>只负责"图片 -> 带坐标的文字框"，版面解析仍在 {@link HmiTextParser}。
 * 服务没启动或调用失败时，{@link HmiOcrService} 会降级到内置 Tesseract。</p>
 */
@Component
class RapidOcrClient {

    private final String baseUrl;
    private final HttpClient http;
    private final ObjectMapper mapper = new ObjectMapper();

    RapidOcrClient(@Value("${app.hmi.ocr-service-url:http://localhost:8100}") String baseUrl) {
        this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        this.http = HttpClient.newBuilder()
                // uvicorn 只支持 HTTP/1.1；默认的 HTTP/2 升级协商会导致请求体发不出去
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5)).build();
    }

    /** 整图识别：返回所有文字框，坐标为原图像素坐标。 */
    List<OcrWord> ocr(byte[] image) throws IOException {
        JsonNode response = post("/ocr", image, Map.of("max_side", "2000"));
        List<OcrWord> words = new ArrayList<>();
        for (JsonNode word : response.path("words")) {
            String text = word.path("text").asText();
            if (text == null || text.isBlank()) {
                continue;
            }
            words.add(OcrWord.of(text.trim(),
                    word.path("left").asInt(), word.path("top").asInt(),
                    word.path("right").asInt(), word.path("bottom").asInt()));
        }
        return words;
    }

    /** 只识别图片中指定矩形区域，返回拼接后的文本。 */
    String region(byte[] image, int left, int top, int right, int bottom) throws IOException {
        Map<String, String> fields = new LinkedHashMap<>();
        fields.put("left", String.valueOf(left));
        fields.put("top", String.valueOf(top));
        fields.put("right", String.valueOf(right));
        fields.put("bottom", String.valueOf(bottom));
        JsonNode response = post("/ocr/region", image, fields);
        return response.path("text").asText("");
    }

    private JsonNode post(String path, byte[] image, Map<String, String> fields) throws IOException {
        String boundary = "hmi" + UUID.randomUUID().toString().replace("-", "");
        HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl + path))
                .timeout(Duration.ofSeconds(180))
                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .POST(HttpRequest.BodyPublishers.ofByteArray(multipart(boundary, image, fields)))
                .build();
        try {
            HttpResponse<byte[]> response = http.send(request, HttpResponse.BodyHandlers.ofByteArray());
            if (response.statusCode() != 200) {
                String body = new String(response.body(), StandardCharsets.UTF_8);
                throw new IOException("OCR 服务返回 HTTP " + response.statusCode() + "："
                        + body.substring(0, Math.min(300, body.length())));
            }
            return mapper.readTree(response.body());
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new IOException("OCR 调用被中断", error);
        }
    }

    private static byte[] multipart(String boundary, byte[] file, Map<String, String> fields)
            throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        String dash = "--" + boundary;
        for (Map.Entry<String, String> field : fields.entrySet()) {
            out.write((dash + "\r\nContent-Disposition: form-data; name=\"" + field.getKey()
                    + "\"\r\n\r\n" + field.getValue() + "\r\n").getBytes(StandardCharsets.UTF_8));
        }
        out.write((dash + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"image.jpg\""
                + "\r\nContent-Type: image/jpeg\r\n\r\n").getBytes(StandardCharsets.UTF_8));
        out.write(file);
        out.write(("\r\n" + dash + "--\r\n").getBytes(StandardCharsets.UTF_8));
        return out.toByteArray();
    }
}
