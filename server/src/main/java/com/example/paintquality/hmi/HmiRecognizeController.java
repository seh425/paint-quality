package com.example.paintquality.hmi;

import com.example.paintquality.common.ApiException;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * HMI 照片识别接口：网页版把照片传上来，服务端返回 5 行车号 + 车型。
 *
 * <p>登录校验由全局拦截器处理（/api/** 都需要 Bearer token）。</p>
 */
@RestController
@RequestMapping("/api/hmi")
public class HmiRecognizeController {

    private final HmiOcrService ocrService;

    public HmiRecognizeController(HmiOcrService ocrService) {
        this.ocrService = ocrService;
    }

    @PostMapping("/recognize")
    public HmiRecognizeResponse recognize(@RequestParam("file") MultipartFile file,
            @RequestParam(name = "codes", required = false) String codes) throws IOException {
        if (file == null || file.isEmpty()) {
            throw ApiException.badRequest("请上传 HMI 照片");
        }
        HmiOcrService.Result result = ocrService.recognize(file.getInputStream(), parseCodes(codes));
        return toResponse(result);
    }

    /**
     * 网页上已框选 5 行后调用：只识别框内那一小块（车号列 + 车型列），
     * 比整屏识别快数倍，也不会被日期列、表头干扰。
     */
    @PostMapping("/recognize-crop")
    public HmiRecognizeResponse recognizeCropped(@RequestParam("file") MultipartFile file,
            @RequestParam(name = "codes", required = false) String codes) throws IOException {
        if (file == null || file.isEmpty()) {
            throw ApiException.badRequest("请先在照片上框选 5 行");
        }
        HmiOcrService.Result result = ocrService.recognizeCropped(file.getInputStream(),
                parseCodes(codes));
        return toResponse(result);
    }

    private HmiRecognizeResponse toResponse(HmiOcrService.Result result) {
        List<HmiRecognizeResponse.Row> rows = new ArrayList<>();
        for (HmiTextParser.Row row : result.rows()) {
            // 接口约定最多 5 行（框选多框了几行时，取自下而上的前 5 行）
            if (rows.size() >= 5) {
                break;
            }
            rows.add(new HmiRecognizeResponse.Row(row.carNumber(), row.modelValue()));
        }
        return new HmiRecognizeResponse(rows, result.elapsedMs());
    }

    /** 已知车型码（PVI 码 + HMI 显示值），逗号分隔；用于把识别结果吸附到配置值上。 */
    private Set<String> parseCodes(String codes) {
        Set<String> known = new LinkedHashSet<>();
        if (codes == null || codes.isBlank()) {
            return known;
        }
        for (String code : codes.split("[,，\\s]+")) {
            String trimmed = code.trim().toUpperCase(Locale.ROOT);
            if (!trimmed.isEmpty()) {
                known.add(trimmed);
            }
        }
        return known;
    }
}
