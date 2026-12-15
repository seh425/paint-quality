package com.paintshop.quality.data;

import android.content.Context;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.reflect.TypeToken;
import com.paintshop.quality.model.DraftVehicle;
import com.paintshop.quality.model.HmiModelMapping;
import com.paintshop.quality.model.InspectionRecord;
import com.paintshop.quality.model.RoundInfo;
import com.paintshop.quality.model.User;
import com.paintshop.quality.model.VehicleModel;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Type;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import okhttp3.Call;
import okhttp3.MediaType;
import okhttp3.MultipartBody;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okio.BufferedSink;

public class ApiClient {
    public interface Callback<T> {
        void onSuccess(T data);

        void onError(String message);
    }

    public static class AuthResponse {
        public String token;
        public User user;
    }

    private static final MediaType JSON = MediaType.get("application/json; charset=utf-8");
    private static ApiClient instance;

    public static synchronized ApiClient get(Context context) {
        if (instance == null) {
            instance = new ApiClient(context.getApplicationContext());
        }
        return instance;
    }

    private final Context context;
    private final OkHttpClient client = new OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(90, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .callTimeout(120, TimeUnit.SECONDS)
            .build();
    private final Gson gson = new Gson();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final SessionManager session;

    private ApiClient(Context context) {
        this.context = context;
        session = new SessionManager(context);
    }

    private String url(String path) {
        return session.getBaseUrl() + (path.startsWith("/") ? path.substring(1) : path);
    }

    private <T> void request(String method, String path, Object body, Type type,
                             Callback<T> callback) {
        Request.Builder builder = new Request.Builder().url(url(path));
        String token = session.getToken();
        if (token != null && !token.isEmpty()) {
            builder.header("Authorization", "Bearer " + token);
        }
        if ("GET".equals(method)) {
            builder.get();
        } else if ("DELETE".equals(method)) {
            builder.delete();
        } else {
            Object payload = body == null ? new JsonObject() : body;
            builder.method(method, RequestBody.create(gson.toJson(payload), JSON));
        }
        enqueue(builder.build(), type, callback);
    }

    private <T> void enqueue(Request request, Type type, Callback<T> callback) {
        client.newCall(request).enqueue(new okhttp3.Callback() {
            @Override
            public void onFailure(Call call, IOException error) {
                deliverError(callback, "无法连接服务器，请检查服务器地址、服务端是否启动以及手机与服务器网络是否互通");
            }

            @Override
            public void onResponse(Call call, Response response) {
                String responseBody;
                try {
                    responseBody = response.body() == null ? "" : response.body().string();
                } catch (IOException error) {
                    deliverError(callback, "读取服务器响应失败：" + error.getMessage());
                    return;
                }
                if (!response.isSuccessful()) {
                    deliverError(callback, serverMessage(responseBody, response.code()));
                    return;
                }
                try {
                    T value = null;
                    if (type != null && type != Void.class && !responseBody.trim().isEmpty()) {
                        value = gson.fromJson(responseBody, type);
                    }
                    deliverSuccess(callback, value);
                } catch (RuntimeException error) {
                    deliverError(callback, "服务器返回的数据无法解析");
                }
            }
        });
    }

    private String serverMessage(String body, int status) {
        if (body != null && !body.trim().isEmpty()) {
            try {
                JsonObject object = JsonParser.parseString(body).getAsJsonObject();
                if (object.has("message")) {
                    return object.get("message").getAsString();
                }
                if (object.has("error")) {
                    return object.get("error").getAsString();
                }
            } catch (RuntimeException ignored) {
                // Use the HTTP status when the response is not a JSON error object.
            }
        }
        return "请求失败（HTTP " + status + "）";
    }

    private <T> void deliverSuccess(Callback<T> callback, T value) {
        mainHandler.post(() -> {
            if (callback != null) {
                callback.onSuccess(value);
            }
        });
    }

    private <T> void deliverError(Callback<T> callback, String message) {
        mainHandler.post(() -> {
            if (callback != null) {
                callback.onError(message);
            }
        });
    }

    private Map<String, Object> fields(String inspectorName, String password) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("inspectorName", inspectorName);
        body.put("password", password);
        return body;
    }

    public void register(String inspectorName, String password, Callback<AuthResponse> callback) {
        request("POST", "/api/auth/register", fields(inspectorName, password),
                AuthResponse.class, callback);
    }

    public void login(String inspectorName, String password, Callback<AuthResponse> callback) {
        request("POST", "/api/auth/login", fields(inspectorName, password),
                AuthResponse.class, callback);
    }

    public void updateMyAreas(String area, String checkArea, Callback<User> callback) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("area", area);
        body.put("checkArea", checkArea);
        request("PATCH", "/api/auth/me/areas", body, User.class, callback);
    }

    public void logout(Callback<Void> callback) {
        request("POST", "/api/auth/logout", null, Void.class, callback);
    }

    public void me(Callback<User> callback) {
        request("GET", "/api/auth/me", null, User.class, callback);
    }

    public void listModels(Callback<List<VehicleModel>> callback) {
        request("GET", "/api/models", null,
                new TypeToken<List<VehicleModel>>() { }.getType(), callback);
    }

    public void createModel(String code, String modelName, Callback<VehicleModel> callback) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", code);
        body.put("modelName", modelName);
        request("POST", "/api/models", body, VehicleModel.class, callback);
    }

    public void updateModel(long id, String code, String modelName,
                            Callback<VehicleModel> callback) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", code);
        body.put("modelName", modelName);
        request("PUT", "/api/models/" + id, body, VehicleModel.class, callback);
    }

    public void deleteModel(long id, Callback<Void> callback) {
        request("DELETE", "/api/models/" + id, null, Void.class, callback);
    }

    public void listRecords(String date, Callback<List<InspectionRecord>> callback) {
        listRecords(date, null, callback);
    }

    public void listRecords(String date, String checkArea,
                            Callback<List<InspectionRecord>> callback) {
        String path = "/api/records?date=" + Uri.encode(date);
        if (checkArea != null && !checkArea.trim().isEmpty()) {
            path += "&checkArea=" + Uri.encode(checkArea.trim());
        }
        request("GET", path, null,
                new TypeToken<List<InspectionRecord>>() { }.getType(), callback);
    }

    public void submitBatch(String date, int round, int line, List<DraftVehicle> vehicles,
                            Callback<List<InspectionRecord>> callback) {
        submitBatch(date, round, line, vehicles, false, callback);
    }

    public void submitBatch(String date, int round, int line, List<DraftVehicle> vehicles,
                            boolean doubleCheck, Callback<List<InspectionRecord>> callback) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("workDate", date);
        body.put("roundNumber", round);
        body.put("lineNumber", line);
        body.put("doubleCheck", doubleCheck);
        body.put("vehicles", vehicles);
        request("POST", "/api/records/batches", body,
                new TypeToken<List<InspectionRecord>>() { }.getType(), callback);
    }

    public void getRecordDates(Callback<List<String>> callback) {
        request("GET", "/api/records/dates", null,
                new TypeToken<List<String>>() { }.getType(), callback);
    }

    public void listHmiMappings(Callback<List<HmiModelMapping>> callback) {
        request("GET", "/api/hmi-models", null,
                new TypeToken<List<HmiModelMapping>>() { }.getType(), callback);
    }

    public void createHmiMapping(String hmiValue, String pviCode,
                                 Callback<HmiModelMapping> callback) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("hmiValue", hmiValue);
        body.put("pviCode", pviCode);
        request("POST", "/api/hmi-models", body, HmiModelMapping.class, callback);
    }

    public void updateHmiMapping(long id, String hmiValue, String pviCode,
                                 Callback<HmiModelMapping> callback) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("hmiValue", hmiValue);
        body.put("pviCode", pviCode);
        request("PUT", "/api/hmi-models/" + id, body, HmiModelMapping.class, callback);
    }

    public void deleteHmiMapping(long id, Callback<Void> callback) {
        request("DELETE", "/api/hmi-models/" + id, null, Void.class, callback);
    }

    public void getExcelDates(Callback<List<String>> callback) {
        request("GET", "/api/excel/dates", null,
                new TypeToken<List<String>>() { }.getType(), callback);
    }

    public void getRounds(Callback<List<RoundInfo>> callback) {
        getRounds(null, callback);
    }

    public void getRounds(String checkArea, Callback<List<RoundInfo>> callback) {
        String path = "/api/rounds";
        if (checkArea != null && !checkArea.trim().isEmpty()) {
            path += "?checkArea=" + Uri.encode(checkArea.trim());
        }
        request("GET", path, null,
                new TypeToken<List<RoundInfo>>() { }.getType(), callback);
    }

    public void getExcelAreas(Callback<List<String>> callback) {
        request("GET", "/api/excel/areas", null,
                new TypeToken<List<String>>() { }.getType(), callback);
    }

    public void listUsers(Callback<List<User>> callback) {
        request("GET", "/api/admin/users", null,
                new TypeToken<List<User>>() { }.getType(), callback);
    }

    public void updateUser(User user, Callback<User> callback) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("inspectorName", user.inspectorName);
        body.put("role", user.role);
        body.put("enabled", user.enabled);
        request("PATCH", "/api/admin/users/" + user.id, body, User.class, callback);
    }

    public void deleteUser(long id, Callback<Void> callback) {
        request("DELETE", "/api/admin/users/" + id, null, Void.class, callback);
    }

    public void saveEmail(String email, Callback<Void> callback) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("email", email);
        request("PUT", "/api/profile/email", body, Void.class, callback);
    }

    public void changePassword(String newPassword, Callback<Void> callback) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("newPassword", newPassword);
        request("PUT", "/api/profile/password", body, Void.class, callback);
    }

    public void uploadTemplate(Uri uri, String fileName, String area, Callback<Void> callback) {
        RequestBody fileBody = new RequestBody() {
            @Override
            public MediaType contentType() {
                String mime = context.getContentResolver().getType(uri);
                return MediaType.get(mime == null
                        ? "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet" : mime);
            }

            @Override
            public void writeTo(BufferedSink sink) throws IOException {
                InputStream input = context.getContentResolver().openInputStream(uri);
                if (input == null) {
                    throw new FileNotFoundException("无法读取所选文件");
                }
                try (InputStream stream = input) {
                    byte[] buffer = new byte[8192];
                    int read;
                    while ((read = stream.read(buffer)) != -1) {
                        sink.write(buffer, 0, read);
                    }
                }
            }
        };
        MultipartBody.Builder body = new MultipartBody.Builder()
                .setType(MultipartBody.FORM)
                .addFormDataPart("file", fileName, fileBody);
        if (area != null && !area.trim().isEmpty()) {
            body.addFormDataPart("area", area.trim());
        }
        MultipartBody multipartBody = body.build();
        Request.Builder builder = new Request.Builder().url(url("/api/admin/template")).post(multipartBody);
        String token = session.getToken();
        if (token != null && !token.isEmpty()) {
            builder.header("Authorization", "Bearer " + token);
        }
        enqueue(builder.build(), Void.class, callback);
    }

    public void listTemplates(Callback<List<com.paintshop.quality.model.TemplateSummary>> callback) {
        request("GET", "/api/admin/template/list", null,
                new TypeToken<List<com.paintshop.quality.model.TemplateSummary>>() { }.getType(),
                callback);
    }

    public void deleteTemplate(String area, Callback<Void> callback) {
        request("DELETE", "/api/admin/template?area=" + Uri.encode(area), null,
                Void.class, callback);
    }

    public void downloadTemplateToFile(String area, java.io.File target,
                                       Callback<java.io.File> callback) {
        String path = "/api/admin/template/file?area=" + Uri.encode(area);
        Request.Builder builder = new Request.Builder().url(url(path));
        String token = session.getToken();
        if (token != null && !token.isEmpty()) {
            builder.header("Authorization", "Bearer " + token);
        }
        client.newCall(builder.build()).enqueue(new okhttp3.Callback() {
            @Override
            public void onFailure(Call call, IOException error) {
                mainHandler.post(() -> callback.onError("无法连接服务器：" + error.getMessage()));
            }

            @Override
            public void onResponse(Call call, Response response) {
                try (Response closable = response) {
                    if (!response.isSuccessful()) {
                        String body = response.body() == null ? "" : response.body().string();
                        mainHandler.post(() -> callback.onError(serverMessage(body, response.code())));
                        return;
                    }
                    if (response.body() == null) {
                        mainHandler.post(() -> callback.onError("服务器未返回文件"));
                        return;
                    }
                    java.io.File parent = target.getParentFile();
                    if (parent != null && !parent.exists() && !parent.mkdirs()) {
                        mainHandler.post(() -> callback.onError("无法创建临时目录"));
                        return;
                    }
                    try (InputStream input = response.body().byteStream();
                         java.io.OutputStream output = new java.io.FileOutputStream(target)) {
                        byte[] buffer = new byte[8192];
                        int read;
                        while ((read = input.read(buffer)) != -1) {
                            output.write(buffer, 0, read);
                        }
                    }
                    mainHandler.post(() -> callback.onSuccess(target));
                } catch (IOException error) {
                    mainHandler.post(() -> callback.onError("保存模板失败：" + error.getMessage()));
                }
            }
        });
    }

    public void downloadExcelToFile(String date, java.io.File target,
                                    Callback<java.io.File> callback) {
        downloadExcelToFile(date, null, target, callback);
    }

    public void downloadExcelToFile(String date, String checkArea, java.io.File target,
                                    Callback<java.io.File> callback) {
        String path = "/api/excel/" + Uri.encode(date) + ".xlsx";
        if (checkArea != null && !checkArea.trim().isEmpty()) {
            path += "?checkArea=" + Uri.encode(checkArea.trim());
        }
        Request.Builder builder = new Request.Builder().url(url(path));
        String token = session.getToken();
        if (token != null && !token.isEmpty()) {
            builder.header("Authorization", "Bearer " + token);
        }
        client.newCall(builder.build()).enqueue(new okhttp3.Callback() {
            @Override
            public void onFailure(Call call, IOException error) {
                mainHandler.post(() -> callback.onError("无法连接服务器：" + error.getMessage()));
            }

            @Override
            public void onResponse(Call call, Response response) {
                try (Response closable = response) {
                    if (!response.isSuccessful()) {
                        String body = response.body() == null ? "" : response.body().string();
                        mainHandler.post(() -> callback.onError(serverMessage(body, response.code())));
                        return;
                    }
                    if (response.body() == null) {
                        mainHandler.post(() -> callback.onError("服务器未返回文件"));
                        return;
                    }
                    java.io.File parent = target.getParentFile();
                    if (parent != null && !parent.exists() && !parent.mkdirs()) {
                        mainHandler.post(() -> callback.onError("无法创建临时目录"));
                        return;
                    }
                    try (InputStream input = response.body().byteStream();
                         java.io.OutputStream output = new java.io.FileOutputStream(target)) {
                        byte[] buffer = new byte[8192];
                        int read;
                        while ((read = input.read(buffer)) != -1) {
                            output.write(buffer, 0, read);
                        }
                    }
                    mainHandler.post(() -> callback.onSuccess(target));
                } catch (IOException error) {
                    mainHandler.post(() -> callback.onError("保存Excel失败：" + error.getMessage()));
                }
            }
        });
    }
}
