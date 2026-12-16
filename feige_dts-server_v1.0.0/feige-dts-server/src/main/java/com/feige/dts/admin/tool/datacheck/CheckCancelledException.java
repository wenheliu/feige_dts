package com.feige.dts.admin.tool.datacheck;

/**
 * 校验取消异常：协作式中断，各检查点抛出。
 *
 * @Version 2.1.2
 */
public class CheckCancelledException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public CheckCancelledException() {
        super("校验已取消");
    }
}
