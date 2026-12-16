package com.feige.dts.admin.tool.ddl.ai;

import org.springframework.stereotype.Component;

import java.util.Locale;

/**
 * 按配置选择大模型实现。
 *
 * @ClassName LlmClientFactory
 * @Version 2.1.2
 */
@Component
public class LlmClientFactory {

    public static final String ZHIPU = "zhipu";
    public static final String WENXIN = "wenxin";
    public static final String XUNFEI = "xunfei";
    public static final String OPENAI = "openai";

    private final LlmProperties properties;

    public LlmClientFactory(LlmProperties properties) {
        this.properties = properties;
    }

    public LlmClient create() {
        String provider = properties.getProvider() == null ? ZHIPU : properties.getProvider().toLowerCase(Locale.ROOT);
        switch (provider) {
            case WENXIN:
                return new WenxinLlmClient(properties);
            case XUNFEI:
                return new XunfeiLlmClient(properties);
            case OPENAI:
                return new OpenAiCompatLlmClient(properties);
            case ZHIPU:
            default:
                return new ZhipuLlmClient(properties);
        }
    }
}
