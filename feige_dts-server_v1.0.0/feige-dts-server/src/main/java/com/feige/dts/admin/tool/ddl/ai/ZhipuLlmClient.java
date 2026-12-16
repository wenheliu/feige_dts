package com.feige.dts.admin.tool.ddl.ai;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import org.apache.commons.lang3.StringUtils;

import java.io.IOException;
import java.util.HashMap;
import java.util.Map;

/**
 * 智谱 GLM 客户端。
 * 鉴权最简单（Bearer），建议作为首选接入。
 *
 * @ClassName ZhipuLlmClient
 * @Version 2.1.2
 */
public class ZhipuLlmClient implements LlmClient {

    private static final String ENDPOINT = "https://open.bigmodel.cn/api/paas/v4/chat/completions";

    private final LlmProperties properties;

    public ZhipuLlmClient(LlmProperties properties) {
        this.properties = properties;
    }

    @Override
    public String chat(String systemPrompt, String userPrompt) throws IOException {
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
        body.put("max_tokens", properties.getMaxTokens());

        Map<String, String> headers = new HashMap<>(4);
        headers.put("Content-Type", "application/json");
        headers.put("Authorization", "Bearer " + properties.getApiKey());

        String text = JsonHttp.post(ENDPOINT, headers, body.toJSONString(), properties.getTimeoutMs());
        JSONObject resp = JSON.parseObject(text);
        JSONArray choices = resp.getJSONArray("choices");
        if (choices == null || choices.isEmpty()) {
            throw new IOException("智谱返回内容为空: " + text);
        }
        return choices.getJSONObject(0).getJSONObject("message").getString("content");
    }
}
