package com.feige.dts.admin.tool.datacheck;

/**
 * 单表差异行数达到阈值（diffRowLimit）时抛出，中止该表对比。
 * 由 TableChecker.check 捕获后置状态 DIFF_OVERFLOW，已发现的差异主键正常落库。
 *
 * @Version 2.1.2
 */
public class DiffOverflowException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public DiffOverflowException(String message) {
        super(message);
    }
}
