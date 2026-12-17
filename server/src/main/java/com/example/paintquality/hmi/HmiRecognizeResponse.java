package com.example.paintquality.hmi;

import java.util.List;

/** HMI 识别结果：最多 5 行，自上而下。 */
public record HmiRecognizeResponse(List<Row> rows, long elapsedMs) {

    public record Row(String carNumber, String modelValue) {
    }
}
