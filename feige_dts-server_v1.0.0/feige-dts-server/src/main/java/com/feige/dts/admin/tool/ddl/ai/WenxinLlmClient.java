package com.feige.dts.admin.tool.ddl.ai;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import org.apache.commons.lang3.StringUtils;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

/**
 * 文心一言（千帆）客户端。
 * 需先用 API Key + Secret Key 换取 access_token，token 有效期内缓存复用。
 *
 * @ClassName WenxinLlmClient
 * @Version 2.1.2
 */
public class WenxinLlmClient implements LlmClient {

    private static final String TOKEN_URL =
            "https://aip.baidubce.com/oauth/2.0/token?grant_type=client_credentials&client_id=%s&client_secret=%s";
    private static final String CHAT_URL =
            "https://aip.baidubce.com/rpc/2.0/ai_custom/v1/wenxinworkshop/chat/%s?access_token=%s";

    private final LlmProperties properties;

    private volatile String accessToken;

    private volatile long tokenExpireAt;

    public WenxinLlmClient(LlmProperties properties) {
        this.properties = properties;
    }

    @Override
    public String chat(String systemPrompt, String userPrompt) throws IOException {
        String content = StringUtils.isBlank(systemPrompt) ? userPrompt : systemPrompt + "\n\n" + userPrompt;

        JSONArray messages = new JSONArray();
        JSONObject msg = new JSONObject();
        msg.put("role", "user");
        msg.put("content", content);
        messages.add(msg);

        JSONObject body = new JSONObject();
        body.put("messages", messages);
        body.put("temperature", properties.getTemperature());

        Map<String, String> headers = new HashMap<>(4);
        headers.put("Content-Type", "application/json");

        String url = String.format(CHAT_URL, properties.getModel(), getToken());
        String text = JsonHttp.post(url, headers, body.toJSONString(), properties.getTimeoutMs());
        JSONObject resp = JSON.parseObject(text);
        String result = resp.getString("result");
        if (result == null) {
            throw new IOException("文心返回异常: " + resp.getString("error_msg"));
        }
        return result;
    }

    private synchronized String getToken() throws IOException {
        if (accessToken != null && System.currentTimeMillis() < tokenExpireAt) {
            return accessToken;
        }
        String url = String.format(TOKEN_URL,
                URLEncoder.encode(properties.getApiKey(), StandardCharsets.UTF_8.name()),
                URLEncoder.encode(properties.getSecretKey(), StandardCharsets.UTF_8.name()));
        String text = JsonHttp.get(url, null, properties.getTimeoutMs());
        JSONObject resp = JSON.parseObject(text);
        String token = resp.getString("access_token");
        if (token == null) {
            throw new IOException("获取文心 access_token 失败: " + text);
        }
        accessToken = token;
        // 提前 1 天过期，避免边界失效
        tokenExpireAt = System.currentTimeMillis() + (resp.getLongValue("expires_in") - 86400L) * 1000L;
        return token;
    }
}
