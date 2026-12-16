package com.feige.dts.admin.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.feige.dts.admin.entity.MigrateTableResult;
import org.apache.ibatis.annotations.Mapper;

/**
 * 数据迁移表级进度 Mapper
 *
 * @Version 2.1.2
 */
@Mapper
public interface MigrateTableResultMapper extends BaseMapper<MigrateTableResult> {
}
