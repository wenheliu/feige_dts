package com.feige.dts.admin.tool.ddl;

import com.google.common.collect.Lists;
import com.google.common.collect.Sets;
import com.feige.dts.admin.dto.ColumnMeta;
import com.feige.dts.admin.dto.ConvertOptions;
import com.feige.dts.admin.dto.PrecheckItem;
import com.feige.dts.admin.dto.PrecheckResult;
import com.feige.dts.admin.dto.TableMeta;
import org.apache.commons.lang3.StringUtils;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 迁移前置检查。
 * <p>
 * 主键检查是逐表约束而非整体门禁：DTS 依赖主键做通道切分，无主键的表
 * 无法并发抽取、迁移后缺少聚簇索引。无主键的表不做自动建表，但 DDL 照常生成，
 * 可随转换结果一并下载为 SQL 文本，由使用者补充主键后手工执行。
 *
 * @ClassName MigrationPrechecker
 * @Version 2.1.2
 */
public class MigrationPrechecker {

    private static final int MAX_IDENTIFIER_LEN = 64;

    /**
     * @param metas      已填充 primaryKeys 与 dstType 的表元数据
     * @param executor   目标端执行器，为 null 时跳过目标端检查
     * @param database   目标库名
     */
    public PrecheckResult check(List<TableMeta> metas, MysqlTargetExecutor executor,
                                String database, ConvertOptions opt) {
        PrecheckResult result = new PrecheckResult();
        result.setTotal(metas.size());

        if (metas.isEmpty()) {
            result.getGlobalIssues().add("未选择任何表");
            result.setPassed(false);
            return result;
        }

        Set<String> existing = Sets.newHashSet();
        boolean targetChecked = false;
        if (executor != null && StringUtils.isNotBlank(database)) {
            targetChecked = true;
            if (!executor.databaseExists(database)) {
                result.getGlobalIssues().add("目标库 " + database + " 不存在");
            } else {
                List<String> names = Lists.newArrayList();
                for (TableMeta m : metas) {
                    names.add(resolveName(m.getName(), opt.isLowerCaseTableName()));
                }
                existing = executor.findExistingTables(database, names);
            }
        }

        for (TableMeta meta : metas) {
            PrecheckItem item = new PrecheckItem();
            item.setTableName(meta.getName());
            item.setHasPrimaryKey(meta.hasPrimaryKey());
            item.setPrimaryKeys(meta.getPrimaryKeys());

            if (meta.getColumns().isEmpty()) {
                item.getIssues().add(new PrecheckItem.Issue(
                        PrecheckItem.LEVEL_BLOCK, PrecheckItem.CODE_NO_COLUMN, "未读取到任何字段，请检查源端权限"));
            }

            // ★ 主键检查（无主键的表已生成补自增主键版 DDL，默认仍不自动建表，执行时按勾选使用）
            if (!meta.hasPrimaryKey()) {
                item.getIssues().add(new PrecheckItem.Issue(
                        PrecheckItem.LEVEL_WARN, PrecheckItem.CODE_NO_PRIMARY_KEY,
                        "表缺少主键；已生成自增主键补主键版 DDL，可下载执行或建表时勾选使用"));
            }

            // 规则未覆盖的类型
            Set<String> unknownTypes = new LinkedHashSet<>();
            for (ColumnMeta col : meta.getColumns()) {
                if (col.isNeedAi()) {
                    unknownTypes.add(col.getSrcType());
                }
            }
            if (!unknownTypes.isEmpty()) {
                item.getIssues().add(new PrecheckItem.Issue(
                        PrecheckItem.LEVEL_WARN, PrecheckItem.CODE_UNSUPPORTED_TYPE,
                        "存在未内置映射的类型：" + String.join(", ", unknownTypes) + "，建议启用 AI 转换"));
            }

            // 标识符长度
            if (meta.getName() != null && meta.getName().length() > MAX_IDENTIFIER_LEN) {
                item.getIssues().add(new PrecheckItem.Issue(
                        PrecheckItem.LEVEL_WARN, PrecheckItem.CODE_NAME_TOO_LONG,
                        "表名长度 " + meta.getName().length() + " 超过 MySQL 上限 64，将被截断"));
            }
            for (ColumnMeta col : meta.getColumns()) {
                if (col.getName() != null && col.getName().length() > MAX_IDENTIFIER_LEN) {
                    item.getIssues().add(new PrecheckItem.Issue(
                            PrecheckItem.LEVEL_WARN, PrecheckItem.CODE_NAME_TOO_LONG,
                            "字段 " + col.getName() + " 长度超过 MySQL 上限 64，将被截断"));
                    break;
                }
            }

            // 目标库已存在同名表
            if (targetChecked && existing.contains(resolveName(meta.getName(), opt.isLowerCaseTableName()))) {
                item.getIssues().add(new PrecheckItem.Issue(
                        PrecheckItem.LEVEL_WARN, PrecheckItem.CODE_TARGET_EXISTS,
                        "目标库已存在同名表，按当前冲突策略（" + opt.getConflictStrategy() + "）处理"));
            }

            String level = PrecheckItem.LEVEL_PASS;
            for (PrecheckItem.Issue issue : item.getIssues()) {
                if (PrecheckItem.LEVEL_BLOCK.equals(issue.getLevel())) {
                    level = PrecheckItem.LEVEL_BLOCK;
                    break;
                }
                level = PrecheckItem.LEVEL_WARN;
            }
            item.setLevel(level);

            if (PrecheckItem.LEVEL_BLOCK.equals(level)) {
                result.setBlockCount(result.getBlockCount() + 1);
            } else if (PrecheckItem.LEVEL_WARN.equals(level)) {
                result.setWarnCount(result.getWarnCount() + 1);
            } else {
                result.setPassCount(result.getPassCount() + 1);
            }
            result.getItems().add(item);
        }

        result.setPassed(result.getBlockCount() == 0 && result.getGlobalIssues().isEmpty());
        return result;
    }

    private String resolveName(String name, boolean lowerCase) {
        if (name == null) {
            return StringUtils.EMPTY;
        }
        return lowerCase ? name.toLowerCase(Locale.ROOT) : name;
    }
}
