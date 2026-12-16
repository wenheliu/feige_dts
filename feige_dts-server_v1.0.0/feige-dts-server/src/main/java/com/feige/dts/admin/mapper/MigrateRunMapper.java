package com.feige.dts.admin.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.feige.dts.admin.entity.MigrateRun;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.Date;
import java.util.List;
import java.util.Map;

/**
 * 数据迁移执行记录 Mapper
 *
 * @Version 2.1.2
 */
@Mapper
public interface MigrateRunMapper extends BaseMapper<MigrateRun> {

    /**
     * 按天统计迁移成功/失败数量（含起始日，不含结束日）
     */
    @Select("SELECT DATE_FORMAT(start_time, '%Y-%m-%d') AS day, status AS status, COUNT(*) AS cnt " +
            "FROM feige_migrate_run WHERE start_time >= #{start} AND start_time < #{end} " +
            "AND status IN ('SUCCESS', 'FAILED') GROUP BY day, status ORDER BY day ASC")
    List<Map<String, Object>> countByDayAndStatus(@Param("start") Date start, @Param("end") Date end);
}
