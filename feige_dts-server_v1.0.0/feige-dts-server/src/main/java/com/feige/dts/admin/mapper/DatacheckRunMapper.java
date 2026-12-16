package com.feige.dts.admin.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.feige.dts.admin.entity.DatacheckRun;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.Date;
import java.util.List;
import java.util.Map;

/**
 * 一致性校验执行历史 Mapper
 *
 * @Version 2.1.2
 */
@Mapper
public interface DatacheckRunMapper extends BaseMapper<DatacheckRun> {

    /**
     * 按天统计校验成功/失败数量（含起始日，不含结束日）
     */
    @Select("SELECT DATE_FORMAT(start_time, '%Y-%m-%d') AS day, status AS status, COUNT(*) AS cnt " +
            "FROM feige_datacheck_run WHERE start_time >= #{start} AND start_time < #{end} " +
            "AND status IN ('SUCCESS', 'FAILED') GROUP BY day, status ORDER BY day ASC")
    List<Map<String, Object>> countByDayAndStatus(@Param("start") Date start, @Param("end") Date end);
}
