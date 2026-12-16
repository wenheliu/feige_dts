package com.feige.dts.admin.tool.ddl.ai;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 大模型配置。写在 application.yml 的 llm 节点下。
 *
 * @ClassName LlmProperties
 * @Version 2.1.2
 */
@Data
@Component
@ConfigurationProperties(prefix = "llm")
public class LlmProperties {

    private boolean enabled = false;

    /**
     * zhipu / wenxin / xunfei / openai
     */
    private String provider = "zhipu";

    /**
     * openai 兼容协议服务地址（new-api 等网关），如 https://your-gateway.com/v1；
     * provider 为 openai 时必填；以 /chat/completions 结尾时不再自动拼接
     */
    private String baseUrl;

    /**
     * zhipu: glm-4-flash | wenxin: ernie-4.0 | xunfei: generalv3
     */
    private String model = "glm-4-flash";

    private String apiKey;

    /**
     * 文心需要（Secret Key）
     */
    private String secretKey;

    /**
     * 讯飞需要（APPID）
     */
    private String appId;

    private int timeoutMs = 60000;

    private double temperature = 0;

    /**
     * 单次 AI 请求输出 token 上限（安全帽）。
     * 实际每次请求的 max_tokens 按批大小自动放大（每表 4096），以该值为上限，防止输出截断。
     */
    private int maxTokens = 32768;

    /**
     * 请求体附加 thinking: {type: disabled} 关闭思考（智谱 GLM-4.5+ / GLM-5 系列；
     * 仅 openai 兼容模式使用，网关不识别时可能报错则关掉此开关）
     */
    private boolean disableThinking = false;

    /**
     * 已废弃：批大小由前端 ConvertOptions.aiBatchSize 传入（默认 5，范围 1~20），yml 不再配置
     */
    private int batchSize = 10;

    /**
     * AI 调用失败时自动回落到规则引擎结果
     */
    private boolean fallbackToRule = true;
}
