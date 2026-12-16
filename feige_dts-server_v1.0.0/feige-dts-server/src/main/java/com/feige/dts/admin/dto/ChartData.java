package com.feige.dts.admin.dto;

import lombok.Data;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.List;

/**
 * 折线图数据（成功/失败按天）
 *
 * @Version 2.1.2
 */
@Data
public class ChartData implements Serializable {

    private static final long serialVersionUID = 1L;

    private List<String> dayList = new ArrayList<>();

    private List<Long> successData = new ArrayList<>();

    private List<Long> failData = new ArrayList<>();
}
