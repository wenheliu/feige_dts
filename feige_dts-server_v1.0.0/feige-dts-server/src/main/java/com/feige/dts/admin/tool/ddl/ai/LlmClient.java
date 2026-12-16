package com.feige.dts.admin.tool.ddl.ai;

import java.io.IOException;

/**
 * 大模型客户端抽象。
 *
 * @ClassName LlmClient
 * @Version 2.1.2
 */
public interface LlmClient {

    /**
     * @param systemPrompt 系统提示词
     * @param userPrompt   用户提示词
     * @return 模型返回的文本
     */
    String chat(String systemPrompt, String userPrompt) throws IOException;

    /**
     * 带单次输出预算（max_tokens）的调用；实现方不支持动态预算时回落默认值
     *
     * @param maxTokens 本次回答允许的最大输出 token 数，&lt;=0 时由实现方取自身默认
     */
    default String chat(String systemPrompt, String userPrompt, int maxTokens) throws IOException {
        return chat(systemPrompt, userPrompt);
    }
}
