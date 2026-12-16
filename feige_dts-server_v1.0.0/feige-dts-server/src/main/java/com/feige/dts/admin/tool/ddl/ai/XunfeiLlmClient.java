package com.feige.dts.admin.tool.ddl.ai;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import org.apache.commons.lang3.StringUtils;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Base64;
import java.util.Date;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;

/**
 * 讯飞星火客户端（HTTP 版 + HMAC-SHA256 签名）。
 * 使用 HTTP 对话接口而非 WebSocket，便于在服务端同步调用。
 *
 * @ClassName XunfeiLlmClient
 * @Version 2.1.2
 */
public class XunfeiLlmClient implements LlmClient {

    private static final String HOST = "spark-api.xf-yun.com";
    private static final String SCHEME = "https://";

    private final LlmProperties properties;

    public XunfeiLlmClient(LlmProperties properties) {
        this.properties = properties;
    }

    @Override
    public String chat(String systemPrompt, String userPrompt) throws IOException {
        String path = pathOf(properties.getModel());
        String date = rfc1123(new Date());
        String requestLine = "POST " + path + " HTTP/1.1";
        String signatureOrigin = "host: " + HOST + "\n" + "date: " + date + "\n" + requestLine;
        String signature = base64(hmacSha256(signatureOrigin, properties.getSecretKey()));
        String authorizationOrigin = String.format(
                "api_key=\"%s\", algorithm=\"hmac-sha256\", headers=\"host date request-line\", signature=\"%s\"",
                properties.getApiKey(), signature);
        String authorization = base64(authorizationOrigin.getBytes(StandardCharsets.UTF_8));

        String url = SCHEME + HOST + path
                + "?authorization=" + enc(authorization)
                + "&date=" + enc(date)
                + "&host=" + enc(HOST);

        String content = StringUtils.isBlank(systemPrompt) ? userPrompt : systemPrompt + "\n\n" + userPrompt;

        JSONObject header = new JSONObject();
        header.put("app_id", properties.getAppId());
        header.put("uid", "feige-dts");

        JSONObject chatParam = new JSONObject();
        chatParam.put("domain", properties.getModel());
        chatParam.put("temperature", properties.getTemperature());
        chatParam.put("max_tokens", Math.min(properties.getMaxTokens(), 4096));

        JSONObject parameter = new JSONObject();
        parameter.put("chat", chatParam);

        JSONArray textArr = new JSONArray();
        JSONObject msg = new JSONObject();
        msg.put("role", "user");
        msg.put("content", content);
        textArr.add(msg);

        JSONObject message = new JSONObject();
        message.put("text", textArr);

        JSONObject payload = new JSONObject();
        payload.put("message", message);

        JSONObject body = new JSONObject();
        body.put("header", header);
        body.put("parameter", parameter);
        body.put("payload", payload);

        Map<String, String> headers = new HashMap<>(4);
        headers.put("Content-Type", "application/json");

        String respText = JsonHttp.post(url, headers, body.toJSONString(), properties.getTimeoutMs());
        JSONObject resp = JSON.parseObject(respText);
        JSONObject respHeader = resp.getJSONObject("header");
        if (respHeader == null || respHeader.getIntValue("code") != 0) {
            throw new IOException("讯飞返回错误: " + respText);
        }
        return resp.getJSONObject("payload")
                .getJSONObject("choices")
                .getJSONArray("text")
                .getJSONObject(0)
                .getString("content");
    }

    private String pathOf(String model) {
        if (model == null) {
            return "/v3.1/chat";
        }
        String m = model.toLowerCase(Locale.ROOT);
        if (m.startsWith("4.0")) {
            return "/v4.0/chat";
        }
        if (m.contains("3.5")) {
            return "/v3.5/chat";
        }
        return "/v3.1/chat";
    }

    private String rfc1123(Date date) {
        SimpleDateFormat sdf = new SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss z", Locale.US);
        sdf.setTimeZone(TimeZone.getTimeZone("GMT"));
        return sdf.format(date);
    }

    private byte[] hmacSha256(String data, String secret) throws IOException {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new IOException("签名计算失败: " + e.getMessage());
        }
    }

    private String base64(byte[] bytes) {
        return Base64.getEncoder().encodeToString(bytes);
    }

    private String enc(String value) throws IOException {
        return URLEncoder.encode(value, StandardCharsets.UTF_8.name()).replace("+", "%20");
    }
}
