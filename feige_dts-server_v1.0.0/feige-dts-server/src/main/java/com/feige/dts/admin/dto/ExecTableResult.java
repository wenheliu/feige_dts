package com.feige.dts.admin.dto;

import lombok.Data;

import java.io.Serializable;

/**
 * 单表执行结果
 *
 * @ClassName ExecTableResult
 * @Version 2.1.2
 */
@Data
public class ExecTableResult implements Serializable {

    private static final long serialVersionUID = 1L;

    private String tableName;

    /**
     * 1成功 2失败 3跳过
     */
    private int status = 1;

    private String message;

    private long costMs;

    public static ExecTableResult ok(String tableName, long costMs) {
        ExecTableResult r = new ExecTableResult();
        r.setTableName(tableName);
        r.setStatus(1);
        r.setCostMs(costMs);
        return r;
    }

    public static ExecTableResult fail(String tableName, String message) {
        ExecTableResult r = new ExecTableResult();
        r.setTableName(tableName);
        r.setStatus(2);
        r.setMessage(message);
        return r;
    }

    public static ExecTableResult skip(String tableName, String message) {
        ExecTableResult r = new ExecTableResult();
        r.setTableName(tableName);
        r.setStatus(3);
        r.setMessage(message);
        return r;
    }
}
