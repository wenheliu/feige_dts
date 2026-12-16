package com.feige.dts.admin.tool.ddl.ai;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import com.google.common.collect.Lists;
import com.feige.dts.admin.dto.ColumnMeta;
import com.feige.dts.admin.dto.ConvertOptions;
import com.feige.dts.admin.dto.TableMeta;
import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * 用大模型转换表结构，并就地覆盖 dstDdl。
 * <p>
 * 设计原则：规则引擎先产出全部 DDL 作为兜底。
 * AI 全量模式下（aiForAll）所有表都交给大模型转换；
 * 补充模式下 AI 只处理规则引擎覆盖不到的表。
 * AI 不可用 / 超时 / 返回非法时静默回落规则结果，保证功能仍可用。
 *
 * @ClassName DdlAiEnhancer
 * @Version 2.1.2
 */
@Component
public class DdlAiEnhancer {

    private static final Logger logger = LoggerFactory.getLogger(DdlAiEnhancer.class);

    private static final String SYSTEM_PROMPT = "你是精通 Oracle 到 MySQL 8.0 迁移的数据库专家。\n" +
            "任务：把给定的 Oracle 表结构转换为 MySQL 8.0 的 CREATE TABLE 语句。\n" +
            "要求：\n" +
            "1. 只输出 JSON，不要任何解释文字，不要使用 Markdown 代码块标记。\n" +
            "2. 输出格式为 {\"tables\":[{\"name\":\"表名\",\"ddl\":\"完整 CREATE TABLE 语句\",\"warnings\":[\"注意点\"]}]}\n" +
            "3. 表名使用 `库名`.`表名` 的全限定形式，表名小写，字段名小写，一律用反引号包裹。\n" +
            "4. 严禁重命名、删除或新增任何字段，字段名必须与源表字段一一对应、完全一致（仅允许按第 3 条做大小写归一化）。\n" +
            "5. 原表无主键时保持无主键，不要补充任何自增主键，只在 warnings 里注明该表无主键。\n" +
            "6. 存储引擎 InnoDB，字符集 utf8mb4，排序规则 utf8mb4_bin。\n" +
            "7. 主键列必须 NOT NULL，并在字段定义末尾声明 PRIMARY KEY (...)。\n" +
            "8. NUMBER(p) 和 NUMBER(p,0) 按 p<=2/4/9/18 映射为 tinyint/smallint/int/bigint，NUMBER(p,s)（s>0）映射为 decimal(p,s)，未声明精度的 NUMBER 映射为 bigint。\n" +
            "9. Oracle DATE 含时分秒，映射为 datetime；CLOB/NCLOB/LONG 映射为 longtext；BLOB/LONG RAW 映射为 longblob。所有 varchar/char 列按字符集 4 字节/字符计的行字节总和不得超过 65535，超限时将最长的若干 varchar 列改为 text，直到达标；未超限的 varchar 列保持 varchar 原样。\n" +
            "10. 保留字段注释，写成 COMMENT 'xxx'。\n" +
            "11. 无法无损转换的地方必须写进 warnings。";

    private final LlmProperties properties;

    private final LlmClientFactory factory;

    public DdlAiEnhancer(LlmProperties properties, LlmClientFactory factory) {
        this.properties = properties;
        this.factory = factory;
    }

    /**
     * AI 默认/上限参数：批大小与并发由前端 ConvertOptions 传入，yml 不再配置。
     * 输出预算 max_tokens 按批大小自动放大（每表 4096），以 llm.max-tokens 为上限。
     */
    private static final int DEFAULT_BATCH_SIZE = 5;
    private static final int MAX_BATCH_SIZE = 20;
    private static final int DEFAULT_CONCURRENCY = 4;
    private static final int MAX_CONCURRENCY = 64;
    private static final int PER_TABLE_TOKEN_BUDGET = 4096;

    /**
     * @return 被 AI 成功转换的表数量
     */
    public int enhance(List<TableMeta> metas, ConvertOptions opt, String database) {
        if (!properties.isEnabled() || opt == null || !opt.isAiEnabled() || metas.isEmpty()) {
            return 0;
        }
        List<TableMeta> targets = Lists.newArrayList();
        if (opt.isAiForAll()) {
            // 全量模式：所有表都交给大模型转换
            targets.addAll(metas);
        } else {
            // 补充模式：只处理规则引擎覆盖不到的表
            for (TableMeta meta : metas) {
                for (ColumnMeta col : meta.getColumns()) {
                    if (col.isNeedAi()) {
                        targets.add(meta);
                        break;
                    }
                }
            }
        }
        if (targets.isEmpty()) {
            logger.info("[DdlAiEnhancer] 全部表均被规则覆盖，跳过 AI 调用");
            return 0;
        }

        LlmClient client = factory.create();
        int batchSize = clampValue(opt.getAiBatchSize(), DEFAULT_BATCH_SIZE, MAX_BATCH_SIZE);
        int concurrency = clampValue(opt.getAiConcurrency(), DEFAULT_CONCURRENCY, MAX_CONCURRENCY);
        int tokenCap = properties.getMaxTokens() > 0 ? properties.getMaxTokens() : 32768;
        int maxTokens = Math.min(Math.max(batchSize * PER_TABLE_TOKEN_BUDGET, 4096), tokenCap);

        List<List<TableMeta>> batches = partition(targets, batchSize);
        long start = System.currentTimeMillis();
        logger.info("[DdlAiEnhancer] AI 转换开始：{} 张表，批大小 {}，并发 {}，输出预算 {} tokens，共 {} 批",
                targets.size(), batchSize, concurrency, maxTokens, batches.size());

        ExecutorService pool = Executors.newFixedThreadPool(Math.min(concurrency, batches.size()));
        int converted = 0;
        try {
            List<Future<Integer>> futures = new ArrayList<>(batches.size());
            for (List<TableMeta> batch : batches) {
                futures.add(pool.submit(() -> convertBatch(client, batch, database, opt, maxTokens)));
            }
            for (Future<Integer> f : futures) {
                converted += f.get();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            logger.warn("[DdlAiEnhancer] AI 转换被中断，未完成批次回落规则结果");
        } catch (ExecutionException e) {
            logger.warn("[DdlAiEnhancer] AI 转换异常: {}", e.getCause() == null ? e.getMessage() : e.getCause().getMessage());
        } finally {
            pool.shutdownNow();
        }
        logger.info("[DdlAiEnhancer] AI 转换结束：成功 {} / {} 张表，耗时 {} ms",
                converted, targets.size(), System.currentTimeMillis() - start);
        return converted;
    }

    /**
     * 转换一个批次；解析失败（多为输出被截断）时自动减半拆批重试，单表仍失败才回落规则结果。
     */
    private int convertBatch(LlmClient client, List<TableMeta> batch, String database, ConvertOptions opt, int maxTokens) {
        try {
            String userPrompt = buildUserPrompt(batch, database, opt);
            String raw = client.chat(systemPrompt(opt), userPrompt, maxTokens);
            return apply(batch, raw);
        } catch (IOException e) {
            logger.warn("[DdlAiEnhancer] AI 调用失败，本批次回落规则结果: {}", e.getMessage());
            for (TableMeta meta : batch) {
                meta.getWarnings().add("AI 转换失败，已使用规则结果：" + e.getMessage());
            }
            return 0;
        } catch (RuntimeException e) {
            if (batch.size() > 1) {
                int mid = batch.size() / 2;
                logger.warn("[DdlAiEnhancer] AI 返回解析失败（{}），{} 张拆为 {}+{} 重试",
                        e.getMessage(), batch.size(), mid, batch.size() - mid);
                List<TableMeta> left = new ArrayList<>(batch.subList(0, mid));
                List<TableMeta> right = new ArrayList<>(batch.subList(mid, batch.size()));
                return convertBatch(client, left, database, opt, maxTokens)
                        + convertBatch(client, right, database, opt, maxTokens);
            }
            logger.warn("[DdlAiEnhancer] AI 返回解析失败（{}），单表重试仍失败，回落规则结果", e.getMessage());
            for (TableMeta meta : batch) {
                meta.getWarnings().add("AI 转换失败（输出可能被截断），已使用规则结果：" + e.getMessage());
            }
            return 0;
        }
    }

    private List<List<TableMeta>> partition(List<TableMeta> targets, int size) {
        List<List<TableMeta>> batches = new ArrayList<>((targets.size() + size - 1) / size);
        for (int i = 0; i < targets.size(); i += size) {
            batches.add(new ArrayList<>(targets.subList(i, Math.min(i + size, targets.size()))));
        }
        return batches;
    }

    /**
     * 前端参数取值收边：null 用默认值，越界截断到 [1, max]
     */
    private int clampValue(Integer v, int def, int max) {
        if (v == null) {
            return def;
        }
        return Math.max(1, Math.min(max, v));
    }

    /**
     * 内置提示词保证输出格式约束；用户自定义提示词作为补充要求追加在后，
     * 不整体替换，避免破坏 JSON 输出格式导致解析失败。
     */
    private String systemPrompt(ConvertOptions opt) {
        String extra = opt == null ? null : opt.getAiPrompt();
        if (StringUtils.isBlank(extra)) {
            return SYSTEM_PROMPT;
        }
        return SYSTEM_PROMPT + "\n\n【用户补充要求——最高优先级】以下要求与上述第 8、9 条类型映射规则冲突时，"
                + "一律以用户补充要求为准；但不得违反第 1~7、10、11 条的输出格式与结构约束：\n" + extra.trim();
    }

    private String buildUserPrompt(List<TableMeta> batch, String database, ConvertOptions opt) {
        JSONArray arr = new JSONArray();
        for (TableMeta meta : batch) {
            JSONObject t = new JSONObject();
            t.put("name", meta.getName());
            t.put("comment", StringUtils.defaultString(meta.getComment()));
            t.put("primaryKeys", meta.getPrimaryKeys());
            JSONArray cols = new JSONArray();
            for (ColumnMeta col : meta.getColumns()) {
                JSONObject c = new JSONObject();
                c.put("name", col.getName());
                c.put("type", col.getSrcType());
                c.put("length", col.getLength());
                c.put("precision", col.getPrecision());
                c.put("scale", col.getScale());
                c.put("nullable", col.isNullable());
                c.put("primaryKey", col.isPrimaryKey());
                c.put("comment", StringUtils.defaultString(col.getComment()));
                cols.add(c);
            }
            t.put("columns", cols);
            arr.add(t);
        }
        return "目标库：" + database + "\n"
                + "字符集：" + opt.getCharset() + "，排序规则：" + opt.getCollate() + "\n"
                + "以下是 Oracle 表结构（JSON）：\n" + arr.toJSONString();
    }

    private int apply(List<TableMeta> batch, String raw) {
        String text = stripFence(raw);
        JSONObject resp = JSON.parseObject(text);
        JSONArray tables = resp.getJSONArray("tables");
        if (tables == null || tables.isEmpty()) {
            return 0;
        }
        int count = 0;
        for (int i = 0; i < tables.size(); i++) {
            JSONObject item = tables.getJSONObject(i);
            String name = item.getString("name");
            String ddl = item.getString("ddl");
            if (StringUtils.isBlank(name) || StringUtils.isBlank(ddl)
                    || !ddl.toUpperCase(Locale.ROOT).contains("CREATE TABLE")) {
                continue;
            }
            TableMeta matched = null;
            for (TableMeta meta : batch) {
                if (meta.getName().equalsIgnoreCase(normalizeName(name))) {
                    matched = meta;
                    break;
                }
            }
            if (matched == null) {
                logger.warn("[DdlAiEnhancer] AI 返回表名 [{}] 无法匹配批次内任何表，忽略该结果", name);
                continue;
            }
            // 无主键表：AI 若擅自补了主键，丢弃该 AI 结果，回落规则引擎正常版（无主键）
            if (!matched.hasPrimaryKey() && hasPrimaryKeyClause(ddl)) {
                matched.getWarnings().add("AI 对无主键表补充了主键，已忽略 AI 结果，使用规则引擎正常版（无主键）");
                logger.warn("[DdlAiEnhancer] 无主键表 [{}] 的 AI 结果含 PRIMARY KEY，已忽略并回落规则结果", matched.getName());
                continue;
            }
            matched.setDstDdl(ddl.trim());
            matched.setAiUsed(true);
            JSONArray warns = item.getJSONArray("warnings");
            if (warns != null) {
                for (int j = 0; j < warns.size(); j++) {
                    matched.getWarnings().add("AI 提示：" + warns.getString(j));
                }
            }
            count++;
        }
        return count;
    }

    /**
     * 模型返回的表名形式不定：可能是纯表名、`库名`.`表名`、库名.表名等，
     * 统一剥掉反引号与库名前缀，取最后一段纯表名再比对；
     * 否则全限定名永远匹配不上，AI 转换结果会被静默丢弃。
     */
    private String normalizeName(String raw) {
        if (raw == null) {
            return StringUtils.EMPTY;
        }
        String s = raw.trim().replace("`", "");
        int dot = s.lastIndexOf('.');
        return dot >= 0 ? s.substring(dot + 1).trim() : s;
    }

    private String stripFence(String text) {
        String s = text == null ? StringUtils.EMPTY : text.trim();
        if (s.startsWith("```")) {
            int nl = s.indexOf('\n');
            if (nl > 0) {
                s = s.substring(nl + 1);
            }
            int end = s.lastIndexOf("```");
            if (end >= 0) {
                s = s.substring(0, end);
            }
        }
        return s.trim();
    }

    /**
     * 判断 DDL 是否声明了主键，用于拦截 AI 给无主键表擅自补主键的行为。
     */
    private boolean hasPrimaryKeyClause(String ddl) {
        if (StringUtils.isBlank(ddl)) {
            return false;
        }
        return ddl.toUpperCase(Locale.ROOT).contains("PRIMARY KEY");
    }
}
