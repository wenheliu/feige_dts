-- ------------------------------------------------------------
-- 飞鸽数据迁移平台（Feige DTS）v1.0.0 全量建表脚本
-- 包含 11 张业务表结构（feige_ 前缀）
-- ------------------------------------------------------------

SET NAMES utf8mb4;

CREATE TABLE `feige_user` (
  `id` int(11) NOT NULL AUTO_INCREMENT,
  `username` varchar(50) NOT NULL COMMENT '账号',
  `password` varchar(100) NOT NULL COMMENT '密码',
  `role` varchar(50) DEFAULT NULL COMMENT '角色：0-普通用户、1-管理员',
  `permission` varchar(255) DEFAULT NULL COMMENT '权限：执行器ID列表，多个逗号分割',
  PRIMARY KEY (`id`) USING BTREE,
  UNIQUE KEY `i_username` (`username`) USING BTREE
) ENGINE=InnoDB AUTO_INCREMENT=2 DEFAULT CHARSET=utf8mb4 ROW_FORMAT=DYNAMIC
;

CREATE TABLE `feige_jdbc_datasource` (
  `id` bigint(20) NOT NULL AUTO_INCREMENT COMMENT '自增主键',
  `datasource_name` varchar(200) NOT NULL COMMENT '数据源名称',
  `datasource` varchar(45) NOT NULL COMMENT '数据源',
  `datasource_group` varchar(200) DEFAULT 'Default' COMMENT '数据源分组',
  `database_name` varchar(45) DEFAULT NULL COMMENT '数据库名',
  `jdbc_username` varchar(100) DEFAULT NULL COMMENT '用户名',
  `jdbc_password` varchar(200) DEFAULT NULL COMMENT '密码',
  `jdbc_url` varchar(500) NOT NULL COMMENT 'jdbc url',
  `jdbc_driver_class` varchar(200) DEFAULT NULL COMMENT 'jdbc驱动类',
  `zk_adress` varchar(200) DEFAULT NULL,
  `status` tinyint(1) NOT NULL DEFAULT '1' COMMENT '状态：0删除 1启用 2禁用',
  `create_by` varchar(20) DEFAULT NULL COMMENT '创建人',
  `create_date` datetime DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  `update_by` varchar(20) DEFAULT NULL COMMENT '更新人',
  `update_date` datetime DEFAULT NULL COMMENT '更新时间',
  `comments` varchar(1000) DEFAULT NULL COMMENT '备注',
  PRIMARY KEY (`id`) USING BTREE
) ENGINE=InnoDB AUTO_INCREMENT=28 DEFAULT CHARSET=utf8mb4 ROW_FORMAT=DYNAMIC COMMENT='jdbc数据源配置'
;

CREATE TABLE `feige_ddl_convert_log` (
  `id` bigint(20) NOT NULL AUTO_INCREMENT,
  `task_id` varchar(64) NOT NULL COMMENT 'preview task id',
  `src_ds_id` bigint(20) DEFAULT NULL,
  `src_schema` varchar(128) DEFAULT NULL,
  `tgt_ds_id` bigint(20) DEFAULT NULL,
  `tgt_database` varchar(128) DEFAULT NULL,
  `table_count` int(11) DEFAULT NULL,
  `create_time` datetime DEFAULT NULL,
  PRIMARY KEY (`id`),
  KEY `idx_create_time` (`create_time`)
) ENGINE=InnoDB AUTO_INCREMENT=78 DEFAULT CHARSET=utf8mb4 COMMENT='ddl convert log'
;

CREATE TABLE `feige_datacheck_task` (
  `id` bigint(20) NOT NULL AUTO_INCREMENT,
  `task_name` varchar(128) NOT NULL COMMENT '任务名',
  `src_ds_id` bigint(20) NOT NULL COMMENT '源数据源id',
  `src_schema` varchar(128) NOT NULL COMMENT '源schema/database',
  `tgt_ds_id` bigint(20) NOT NULL COMMENT '目标数据源id(MySQL)',
  `tgt_schema` varchar(128) NOT NULL COMMENT '目标database',
  `check_config` text COMMENT '校验配置JSON',
  `create_user` varchar(64) DEFAULT NULL COMMENT '创建人',
  `create_time` datetime DEFAULT CURRENT_TIMESTAMP,
  `update_time` datetime DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  `table_config` mediumtext COMMENT '表级配置 JSON：[{"srcTable":"","tgtTable":"","batchSize":null,"checkShards":null}]（null=继承全局）',
  PRIMARY KEY (`id`),
  KEY `idx_create_time` (`create_time`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='一致性校验任务'
;

CREATE TABLE `feige_datacheck_run` (
  `id` bigint(20) NOT NULL AUTO_INCREMENT,
  `task_id` bigint(20) NOT NULL,
  `status` varchar(16) NOT NULL DEFAULT 'RUNNING' COMMENT 'RUNNING/SUCCESS/FAILED/CANCELED',
  `total_tables` int(11) DEFAULT '0' COMMENT '对比表总数',
  `done_tables` int(11) DEFAULT '0' COMMENT '已完成表数(进度)',
  `content_checked` int(11) DEFAULT '0' COMMENT '参与内容对比表数',
  `match_count` int(11) DEFAULT '0' COMMENT '内容一致表数',
  `diff_count` int(11) DEFAULT '0' COMMENT '内容差异表数',
  `no_pk_count` int(11) DEFAULT '0' COMMENT '无主键仅行数对比表数',
  `error_count` int(11) DEFAULT '0' COMMENT '错误表数',
  `overflow_count` int(11) DEFAULT '0' COMMENT '差异行数超阈值中止对比的表数',
  `row_count_diff_count` int(11) DEFAULT '0' COMMENT '行数不一致表数',
  `match_rate` decimal(5,1) DEFAULT NULL COMMENT '一致率%',
  `src_table_count` int(11) DEFAULT '0' COMMENT '源端表数',
  `tgt_table_count` int(11) DEFAULT '0' COMMENT '目标端表数',
  `only_in_src` text COMMENT '仅源端存在的表',
  `only_in_tgt` text COMMENT '仅目标端存在的表',
  `report_path` varchar(512) DEFAULT NULL COMMENT '报告文件路径',
  `error_msg` varchar(1024) DEFAULT NULL,
  `start_time` datetime DEFAULT NULL,
  `end_time` datetime DEFAULT NULL,
  PRIMARY KEY (`id`),
  KEY `idx_task_id` (`task_id`),
  KEY `idx_start_time` (`start_time`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='一致性校验执行历史'
;

CREATE TABLE `feige_datacheck_table_result` (
  `id` bigint(20) NOT NULL AUTO_INCREMENT,
  `run_id` bigint(20) NOT NULL,
  `src_table` varchar(128) NOT NULL COMMENT '源表名',
  `tgt_table` varchar(128) NOT NULL COMMENT '目标表名',
  `check_mode` varchar(16) DEFAULT NULL COMMENT 'full/sample/count_only',
  `status` varchar(16) NOT NULL DEFAULT 'DONE' COMMENT 'PENDING 待对比/RUNNING 对比中/DONE 完成',
  `pk_columns` varchar(256) DEFAULT NULL COMMENT '主键列(逗号分隔)',
  `src_rows` bigint(20) DEFAULT '0' COMMENT '源行数',
  `tgt_rows` bigint(20) DEFAULT '0' COMMENT '目标行数',
  `row_count_match` tinyint(1) DEFAULT NULL COMMENT '行数是否一致',
  `sampled_rows` int(11) DEFAULT '0' COMMENT '采样/对比行数',
  `compared_rows` int(11) NOT NULL DEFAULT '0' COMMENT '已完成对比行数（对比中动态刷新）',
  `matched_rows` int(11) DEFAULT '0' COMMENT '一致行数',
  `diff_rows` int(11) DEFAULT '0' COMMENT '差异行数',
  `missing_rows` int(11) DEFAULT '0' COMMENT '目标缺失行数',
  `extra_rows` int(11) DEFAULT '0' COMMENT '目标端增多行数（目标有源无）',
  `repaired_insert` int(11) DEFAULT '0' COMMENT '边校验边修补充行数',
  `repaired_update` int(11) DEFAULT '0' COMMENT '边校验边修修正行数',
  `content_status` varchar(16) DEFAULT NULL COMMENT 'MATCH/DIFF/NO_PK/ERROR/SKIP',
  `error_msg` varchar(1024) DEFAULT NULL,
  `diff_sample` text COMMENT '差异摘要JSON(前50条)',
  `repaired_delete` int(11) DEFAULT '0' COMMENT '已修复-对齐删除目标端增多行数',
  PRIMARY KEY (`id`),
  KEY `idx_run_id` (`run_id`),
  KEY `idx_run_table` (`run_id`,`src_table`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='一致性校验表级结果'
;

CREATE TABLE `feige_datacheck_diff_row` (
  `id` bigint(20) NOT NULL AUTO_INCREMENT,
  `run_id` bigint(20) NOT NULL COMMENT '所属校验 run',
  `task_id` bigint(20) NOT NULL,
  `src_table` varchar(128) NOT NULL COMMENT '源表',
  `tgt_table` varchar(128) NOT NULL COMMENT '目标表',
  `pk_columns` varchar(512) DEFAULT NULL COMMENT '主键列名，逗号分隔',
  `pk_value` varchar(1024) NOT NULL COMMENT '主键值 JSON 数组（复合主键为多元素）',
  `diff_type` varchar(20) NOT NULL COMMENT 'TGT_MISSING 目标缺少 / TGT_DIFF 内容差异 / TGT_EXTRA 目标增多',
  `repair_status` varchar(16) DEFAULT 'PENDING' COMMENT 'PENDING/FIXED/SKIPPED',
  `create_time` datetime DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`),
  KEY `idx_run_table` (`run_id`,`src_table`),
  KEY `idx_type` (`diff_type`),
  KEY `idx_repair` (`repair_status`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='校验差异主键明细'
;

CREATE TABLE `feige_datacheck_repair` (
  `id` bigint(20) NOT NULL AUTO_INCREMENT,
  `batch_id` bigint(20) NOT NULL COMMENT '修复批次（一次修复多表聚合）',
  `task_id` bigint(20) NOT NULL,
  `run_id` bigint(20) DEFAULT NULL COMMENT '触发它的校验 run（自动闭环）',
  `src_table` varchar(128) NOT NULL,
  `tgt_table` varchar(128) NOT NULL,
  `trigger_type` varchar(16) NOT NULL DEFAULT 'AUTO' COMMENT 'AUTO 自动闭环 / MANUAL 手动',
  `status` varchar(20) NOT NULL DEFAULT 'PENDING' COMMENT 'PENDING/RUNNING/SUCCESS/FAILED/CANCELED/SKIP_NOPK/SKIP_OVERFLOW',
  `checked_rows` bigint(20) DEFAULT '0' COMMENT '已扫描对比行数',
  `total_rows` bigint(20) DEFAULT '0' COMMENT '源表总行数',
  `insert_rows` bigint(20) DEFAULT '0' COMMENT '补充行数（目标缺失）',
  `update_rows` bigint(20) DEFAULT '0' COMMENT '修正行数（内容差异）',
  `delete_rows` bigint(20) DEFAULT '0' COMMENT '删除行数（目标增多，需开启对齐删除）',
  `round_no` int(11) DEFAULT '1' COMMENT '第几轮修复',
  `recheck_status` varchar(16) DEFAULT NULL COMMENT '复检结果 MATCH/DIFF',
  `recheck_diff` int(11) DEFAULT NULL COMMENT '复检剩余差异数',
  `error_msg` text,
  `start_time` datetime DEFAULT NULL,
  `end_time` datetime DEFAULT NULL,
  PRIMARY KEY (`id`),
  KEY `idx_batch` (`batch_id`),
  KEY `idx_task` (`task_id`),
  KEY `idx_run` (`run_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='校验差异修复记录'
;

CREATE TABLE `feige_migrate_task` (
  `id` bigint(20) NOT NULL AUTO_INCREMENT,
  `task_name` varchar(128) NOT NULL COMMENT '任务名',
  `src_ds_id` bigint(20) NOT NULL COMMENT '源数据源 id（正向=Oracle，反向=MySQL）',
  `src_schema` varchar(128) NOT NULL COMMENT '源 schema（Oracle）或 database（MySQL）',
  `tgt_ds_id` bigint(20) NOT NULL COMMENT '目标数据源 id',
  `tgt_schema` varchar(128) NOT NULL COMMENT '目标 database（MySQL）或 schema（Oracle）',
  `table_mapping` mediumtext COMMENT '表映射 JSON：[{"srcTable":"","tgtTable":"","pkColumns":""}]',
  `sync_mode` varchar(20) NOT NULL DEFAULT 'FULL' COMMENT 'FULL 全量 / INCREMENTAL 增量 / FULL_PLUS_INCR 全量+增量',
  `read_mode` varchar(20) NOT NULL DEFAULT 'SNAPSHOT' COMMENT 'SNAPSHOT 一致性快照读 / NORMAL 普通读',
  `migrate_config` varchar(1000) DEFAULT NULL COMMENT '配置 JSON：concurrency/batchSize/truncate/fetchSize',
  `last_scn` bigint(20) DEFAULT NULL COMMENT '增量水位：Oracle SCN（正向，二期用）',
  `last_binlog_file` varchar(64) DEFAULT NULL COMMENT '增量水位：MySQL binlog 文件（反向，二期用）',
  `last_binlog_pos` bigint(20) DEFAULT NULL COMMENT '增量水位：binlog 位点（反向，二期用）',
  `create_time` datetime DEFAULT CURRENT_TIMESTAMP,
  `update_time` datetime DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  `terminated` tinyint(4) NOT NULL DEFAULT '0' COMMENT 'task terminated(1=final,no restart; last_scn kept)',
  PRIMARY KEY (`id`),
  KEY `idx_task_name` (`task_name`)
) ENGINE=InnoDB AUTO_INCREMENT=40 DEFAULT CHARSET=utf8mb4 COMMENT='数据迁移任务'
;

CREATE TABLE `feige_migrate_run` (
  `id` bigint(20) NOT NULL AUTO_INCREMENT,
  `task_id` bigint(20) NOT NULL COMMENT '任务 id',
  `mode` varchar(10) NOT NULL COMMENT '本轮类型：full 全量 / incr 增量',
  `status` varchar(20) NOT NULL COMMENT 'RUNNING/SUCCESS/FAILED/CANCELED',
  `total_tables` int(11) DEFAULT '0' COMMENT '参与迁移表数',
  `done_tables` int(11) DEFAULT '0' COMMENT '已处理表数（含失败）',
  `success_tables` int(11) DEFAULT '0',
  `failed_tables` int(11) DEFAULT '0',
  `total_rows` bigint(20) DEFAULT '0' COMMENT '总迁移行数（全量为各表 done 之和）',
  `inserted_rows` bigint(20) DEFAULT '0' COMMENT '增量插入行数（二期）',
  `updated_rows` bigint(20) DEFAULT '0' COMMENT '增量更新行数（二期）',
  `deleted_rows` bigint(20) DEFAULT '0' COMMENT '增量删除行数（二期）',
  `start_scn` bigint(20) DEFAULT NULL COMMENT '本轮起点：SCN 或 binlog pos（二期增量）',
  `end_scn` bigint(20) DEFAULT NULL COMMENT '本轮终点：SCN 或 binlog pos（二期增量）',
  `error_msg` text,
  `start_time` datetime DEFAULT NULL,
  `end_time` datetime DEFAULT NULL,
  PRIMARY KEY (`id`),
  KEY `idx_task_id` (`task_id`)
) ENGINE=InnoDB AUTO_INCREMENT=220 DEFAULT CHARSET=utf8mb4 COMMENT='数据迁移执行记录'
;

CREATE TABLE `feige_migrate_table_result` (
  `id` bigint(20) NOT NULL AUTO_INCREMENT,
  `run_id` bigint(20) NOT NULL,
  `src_table` varchar(128) NOT NULL COMMENT '源表',
  `tgt_table` varchar(128) NOT NULL COMMENT '目标表',
  `pk_columns` varchar(256) DEFAULT NULL COMMENT '主键列（逗号分隔，展示用）',
  `status` varchar(20) NOT NULL COMMENT 'PENDING/RUNNING/SUCCESS/FAILED/CANCELED',
  `total_rows` bigint(20) DEFAULT '0' COMMENT '源表总行数（进度分母）',
  `done_rows` bigint(20) DEFAULT '0' COMMENT '已迁移行数',
  `error_msg` text,
  `start_scn` bigint(20) DEFAULT NULL COMMENT '增量模式:该表增量起始SCN(全量记录为空)',
  `cost_ms` bigint(20) DEFAULT NULL COMMENT '单表耗时',
  PRIMARY KEY (`id`),
  KEY `idx_run_id` (`run_id`)
) ENGINE=InnoDB AUTO_INCREMENT=5812 DEFAULT CHARSET=utf8mb4 COMMENT='数据迁移表级进度'
;

