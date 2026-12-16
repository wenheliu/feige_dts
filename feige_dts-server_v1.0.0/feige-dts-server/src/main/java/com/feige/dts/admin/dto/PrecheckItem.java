package com.feige.dts.admin.dto;

import lombok.Data;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.List;

/**
 * 单表迁移前置检查结果
 *
 * @ClassName PrecheckItem
 * @Version 2.1.2
 */
@Data
public class PrecheckItem implements Serializable {

    private static final long serialVersionUID = 1L;

    public static final String LEVEL_PASS = "PASS";
    public static final String LEVEL_WARN = "WARN";
    public static final String LEVEL_BLOCK = "BLOCK";

    public static final String CODE_NO_PRIMARY_KEY = "NO_PRIMARY_KEY";
    public static final String CODE_UNSUPPORTED_TYPE = "UNSUPPORTED_TYPE";
    public static final String CODE_NAME_TOO_LONG = "NAME_TOO_LONG";
    public static final String CODE_TARGET_EXISTS = "TARGET_EXISTS";
    public static final String CODE_NO_COLUMN = "NO_COLUMN";

    private String tableName;

    private boolean hasPrimaryKey;

    private List<String> primaryKeys = new ArrayList<>();

    /**
     * PASS / WARN / BLOCK
     */
    private String level = LEVEL_PASS;

    private List<Issue> issues = new ArrayList<>();

    @Data
    public static class Issue implements Serializable {
        private static final long serialVersionUID = 1L;

        /**
         * BLOCK / WARN
         */
        private String level;

        private String code;

        private String message;

        public Issue(String level, String code, String message) {
            this.level = level;
            this.code = code;
            this.message = message;
        }
    }
}
