package com.feige.dts.admin.tool.ddl.ai;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import org.apache.commons.lang3.StringUtils;

import java.io.IOException;
import java.util.HashMap;
import java.util.Map;

/**
 * OpenAI 兼容协议客户端。
 * 适用于 new-api 等所有 OpenAI Chat Completions 格式的网关或服务：
 * POST {baseUrl}/chat/completions，Bearer 鉴权，响应取 choices[0].message.content。
 *
 * @ClassName OpenAiCompatLlmClient
 * @Version 2.1.2
 */
public class OpenAiCompatLlmClient implements LlmClient {

    private final LlmProperties properties;

    public OpenAiCompatLlmClient(LlmProperties properties) {
        this.properties = properties;
    }

    @Override
    public String chat(String systemPrompt, String userPrompt) throws IOException {
        return chat(systemPrompt, userPrompt, properties.getMaxTokens());
    }

    @Override
    public String chat(String systemPrompt, String userPrompt, int maxTokens) throws IOException {
        String endpoint = endpoint();
        JSONArray messages = new JSONArray();
        if (StringUtils.isNotBlank(systemPrompt)) {
            JSONObject sys = new JSONObject();
            sys.put("role", "system");
            sys.put("content", systemPrompt);
            messages.add(sys);
        }
        JSONObject user = new JSONObject();
        user.put("role", "user");
        user.put("content", userPrompt);
        messages.add(user);

        JSONObject body = new JSONObject();
        body.put("model", properties.getModel());
        body.put("messages", messages);
        body.put("temperature", properties.getTemperature());
        body.put("max_tokens", maxTokens > 0 ? maxTokens : properties.getMaxTokens());
        if (properties.isDisableThinking()) {
            JSONObject thinking = new JSONObject();
            thinking.put("type", "disabled");
            body.put("thinking", thinking);
        }

        Map<String, String> headers = new HashMap<>(4);
        headers.put("Content-Type", "application/json");
        headers.put("Authorization", "Bearer " + properties.getApiKey());

        String text = JsonHttp.post(endpoint, headers, body.toJSONString(), properties.getTimeoutMs());
        JSONObject resp = JSON.parseObject(text);
        JSONArray choices = resp.getJSONArray("choices");
        if (choices == null || choices.isEmpty()) {
            throw new IOException("模型返回内容为空: " + text);
        }
        return choices.getJSONObject(0).getJSONObject("message").getString("content");
    }

    /**
     * baseUrl 填到 /v1 即可；若已填完整 /chat/completions 则原样使用
     */
    private String endpoint() throws IOException {
        String base = properties.getBaseUrl();
        if (StringUtils.isBlank(base)) {
            throw new IOException("llm.base-url 未配置，openai 兼容模式必须填写服务地址");
        }
        String url = base.trim();
        if (url.endsWith("/")) {
            url = url.substring(0, url.length() - 1);
        }
        if (url.endsWith("/chat/completions")) {
            return url;
        }
        return url + "/chat/completions";
    }
}
