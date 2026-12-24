<template>
  <div class="app-container">
    <el-tabs v-model="activeTab" @tab-click="onTabChange">
      <!-- ==================== 校验任务 ==================== -->
      <el-tab-pane label="校验任务" name="task">
        <div class="filter-container">
          <el-input
            v-model="taskQuery.searchName"
            placeholder="按任务名搜索"
            style="width: 220px"
            class="filter-item"
            clearable
            @keyup.enter.native="loadTasks"
          />
          <el-button class="filter-item" type="primary" icon="el-icon-search" @click="loadTasks">搜索</el-button>
          <el-button class="filter-item" type="success" icon="el-icon-plus" @click="openCreate">新建任务</el-button>
        </div>
        <el-table v-loading="taskLoading" :data="taskList" border fit highlight-current-row>
          <el-table-column label="ID" prop="id" width="70" align="center" />
          <el-table-column label="任务名" prop="taskName" min-width="160" show-overflow-tooltip />
          <el-table-column label="源端" min-width="150" show-overflow-tooltip>
            <template slot-scope="{row}">
              <el-tag size="mini" :type="dsTypeOf(row.srcDsId) === 'oracle' ? 'warning' : 'primary'">
                {{ dsTypeOf(row.srcDsId) || '?' }}
              </el-tag>
              {{ dsNameOf(row.srcDsId) }} / {{ row.srcSchema }}
            </template>
          </el-table-column>
          <el-table-column label="目标端" min-width="150" show-overflow-tooltip>
            <template slot-scope="{row}">
              <el-tag size="mini" type="success">mysql</el-tag>
              {{ dsNameOf(row.tgtDsId) }} / {{ row.tgtSchema }}
            </template>
          </el-table-column>
          <el-table-column label="检查项" width="180" align="center">
            <template slot-scope="{row}">
              <span v-if="configOf(row).checkRowContent">内容对比</span>
              <span v-else>仅行数</span>
              <span style="color:#909399">（{{ configOf(row).sampleTablesAll && !configOf(row).fullTablesAll ? '抽样' : '含全量' }}）</span>
            </template>
          </el-table-column>
          <el-table-column label="创建时间" prop="createTime" width="160" align="center" />
          <el-table-column label="操作" width="240" align="center" fixed="right">
            <template slot-scope="{row}">
              <el-button type="primary" size="mini" icon="el-icon-video-play" @click="runTask(row)">执行</el-button>
              <el-button type="text" size="mini" @click="viewTaskRuns(row)">历史</el-button>
              <el-button type="text" size="mini" @click="openEdit(row)">编辑</el-button>
              <el-button type="text" size="mini" style="color:#F56C6C" @click="removeTask(row)">删除</el-button>
            </template>
          </el-table-column>
        </el-table>
        <el-pagination
          style="margin-top:12px;text-align:right"
          background
          layout="total, prev, pager, next"
          :total="taskTotal"
          :current-page="taskQuery.pageNum"
          :page-size="taskQuery.pageSize"
          @current-change="p => { taskQuery.pageNum = p; loadTasks() }"
        />
      </el-tab-pane>

      <!-- ==================== 执行历史 ==================== -->
      <el-tab-pane label="执行历史" name="run">
        <div class="filter-container">
          <el-button class="filter-item" icon="el-icon-refresh" @click="loadRuns">刷新</el-button>
          <el-tag v-if="hasRunningRun" type="warning" style="margin-left:8px">有校验执行中，每 5 秒自动刷新</el-tag>
        </div>
        <el-table v-loading="runLoading" :data="runList" border fit highlight-current-row>
          <el-table-column label="ID" prop="id" width="70" align="center" />
          <el-table-column label="任务" width="90" align="center">
            <template slot-scope="{row}">{{ taskNameOf(row.taskId) }}</template>
          </el-table-column>
          <el-table-column label="状态" width="120" align="center">
            <template slot-scope="{row}">
              <el-tag v-if="row.status === 'RUNNING'" type="warning" size="mini">
                执行中 {{ row.doneTables }}/{{ row.totalTables || '?' }}
              </el-tag>
              <el-tag v-else-if="row.status === 'SUCCESS'" type="success" size="mini">完成</el-tag>
              <el-tag v-else-if="row.status === 'CANCELED'" type="info" size="mini">已取消</el-tag>
              <el-tag v-else type="danger" size="mini">失败</el-tag>
            </template>
          </el-table-column>
          <el-table-column label="总表" prop="totalTables" width="70" align="center" />
          <el-table-column label="内容一致" width="90" align="center">
            <template slot-scope="{row}"><span style="color:#67C23A">{{ row.matchCount || 0 }}</span></template>
          </el-table-column>
          <el-table-column label="差异" width="70" align="center">
            <template slot-scope="{row}"><span :style="{ color: row.diffCount > 0 ? '#F56C6C' : '#909399' }">{{ row.diffCount || 0 }}</span></template>
          </el-table-column>
          <el-table-column label="无主键" width="80" align="center">
            <template slot-scope="{row}"><span style="color:#E6A23C">{{ row.noPkCount || 0 }}</span></template>
          </el-table-column>
          <el-table-column label="错误" width="70" align="center">
            <template slot-scope="{row}"><span style="color:#F56C6C">{{ row.errorCount || 0 }}</span></template>
          </el-table-column>
          <el-table-column label="一致率" width="90" align="center">
            <template slot-scope="{row}">{{ row.matchRate != null ? row.matchRate + '%' : '-' }}</template>
          </el-table-column>
          <el-table-column label="开始时间" prop="startTime" width="160" align="center" />
          <el-table-column label="操作" width="220" align="center" fixed="right">
            <template slot-scope="{row}">
              <el-button type="primary" size="mini" @click="viewResult(row)">查看结果</el-button>
              <el-button v-if="row.status === 'RUNNING'" type="danger" size="mini" @click="cancelRun(row)">取消</el-button>
              <el-button v-else type="text" size="mini" :disabled="!row.reportPath" @click="downloadReport(row)">报告下载</el-button>
            </template>
          </el-table-column>
        </el-table>
        <el-pagination
          style="margin-top:12px;text-align:right"
          background
          layout="total, prev, pager, next"
          :total="runTotal"
          :current-page="runQuery.pageNum"
          :page-size="runQuery.pageSize"
          @current-change="p => { runQuery.pageNum = p; loadRuns() }"
        />
      </el-tab-pane>
    </el-tabs>

    <!-- ==================== 新建/编辑任务 ==================== -->
    <el-dialog :title="isEdit ? '编辑校验任务' : '新建校验任务'" :visible.sync="taskDialog" width="860px" top="4vh">
      <el-form ref="taskForm" :model="taskForm" :rules="taskRules" label-width="120px" size="small">
        <el-form-item label="任务名" prop="taskName">
          <el-input v-model="taskForm.taskName" placeholder="例如：订单库一致性校验" style="width: 420px" />
        </el-form-item>
        <el-row :gutter="16">
          <el-col :span="12">
            <el-form-item label="源数据源" prop="srcDsId">
              <el-select v-model="taskForm.srcDsId" filterable style="width: 100%" placeholder="Oracle / MySQL 数据源" @change="onSrcDsChange">
                <el-option v-for="d in srcDsList" :key="d.id" :label="d.datasourceName" :value="d.id" />
              </el-select>
            </el-form-item>
            <el-form-item label="源 Schema/库" prop="srcSchema">
              <el-select v-model="taskForm.srcSchema" filterable style="width: 100%" placeholder="选择 Schema" @change="onSrcSchemaChange">
                <el-option v-for="s in srcSchemaList" :key="s" :label="s" :value="s" />
              </el-select>
            </el-form-item>
          </el-col>
          <el-col :span="12">
            <el-form-item label="目标数据源" prop="tgtDsId">
              <el-select v-model="taskForm.tgtDsId" filterable style="width: 100%" placeholder="MySQL 数据源" @change="onTgtDsChange">
                <el-option v-for="d in tgtDsList" :key="d.id" :label="d.datasourceName" :value="d.id" />
              </el-select>
            </el-form-item>
            <el-form-item label="目标库" prop="tgtSchema">
              <el-select v-model="taskForm.tgtSchema" filterable style="width: 100%" placeholder="选择库" @change="loadTgtTables">
                <el-option v-for="d in dbList" :key="d" :label="d" :value="d" />
              </el-select>
            </el-form-item>
          </el-col>
        </el-row>

        <el-divider content-position="left">检查项</el-divider>
        <el-form-item label="">
          <el-checkbox v-model="taskForm.checkConfig.checkTableCount">表个数对比</el-checkbox>
          <el-checkbox v-model="taskForm.checkConfig.checkRowCount">行数对比</el-checkbox>
          <el-checkbox v-model="taskForm.checkConfig.checkRowContent">行内容对比</el-checkbox>
        </el-form-item>

        <template v-if="taskForm.checkConfig.checkRowContent">
          <el-divider content-position="left">表选择（排除 &gt; 全量 &gt; 抽样，未覆盖的共有表默认抽样）</el-divider>
          <el-form-item label="全量对比表（表映射）">
            <div style="width: 100%">
              <div style="margin-bottom: 6px">
                <el-switch v-model="taskForm.checkConfig.fullTablesAll" active-text="全部表" />
                <el-button type="text" icon="el-icon-refresh" style="margin-left: 12px" @click="refreshSrcTables">加载表清单</el-button>
                <el-input v-model="fullTableFilter" size="mini" placeholder="搜索表名" prefix-icon="el-icon-search" clearable style="width: 200px; margin-left: 12px" />
                <span class="tip-text">勾选=纳入全量对比；目标表留空=同名匹配（忽略大小写），匹配不上可手填目标表名</span>
              </div>
              <el-table :data="mapRows" size="mini" border max-height="320" style="width: 100%">
                <el-table-column width="46" align="center">
                  <template slot-scope="{row}">
                    <el-checkbox :value="row.checked" :disabled="taskForm.checkConfig.fullTablesAll" @change="v => toggleFullRow(row.src, v)" />
                  </template>
                </el-table-column>
                <el-table-column label="源表" prop="src" min-width="190" show-overflow-tooltip />
                <el-table-column label="目标表（可改）" min-width="200">
                  <template slot-scope="{row}">
                    <el-input v-model="tableCfgOf(row.src).tgtTable" size="mini" placeholder="留空=同名匹配" />
                  </template>
                </el-table-column>
                <el-table-column label="分批大小" width="130">
                  <template slot-scope="{row}">
                    <el-input v-model="tableCfgOf(row.src).batchSize" size="mini" placeholder="全局" />
                  </template>
                </el-table-column>
                <el-table-column label="表内分片" width="130">
                  <template slot-scope="{row}">
                    <el-input v-model="tableCfgOf(row.src).checkShards" size="mini" placeholder="全局" />
                  </template>
                </el-table-column>
                <el-table-column label="字段映射" width="120" align="center">
                  <template slot-scope="{row}">
                    <el-button type="text" size="mini" @click="openColumnDialog(row.src)">{{ columnLabelOf(row.src) }}</el-button>
                  </template>
                </el-table-column>
              </el-table>
              <div class="tip-text">表级参数优先于全局；留空=继承全局。目标表名按同名（忽略大小写）自动匹配，映射不到可手动填写。字段映射点开配置并保存后生效，未保存=同名映射。</div>
            </div>
          </el-form-item>
          <el-form-item label="抽样对比表（表映射）">
            <div style="width: 100%">
              <div style="margin-bottom: 6px">
                <el-switch v-model="taskForm.checkConfig.sampleTablesAll" active-text="全部表（默认）" />
                <el-button type="text" icon="el-icon-refresh" style="margin-left: 12px" @click="refreshSrcTables">加载表清单</el-button>
                <el-input v-model="sampleTableFilter" size="mini" placeholder="搜索表名" prefix-icon="el-icon-search" clearable style="width: 200px; margin-left: 12px" />
                <span class="tip-text">勾选=纳入抽样对比；目标表/分批/分片/字段映射与全量共用同一份表级配置</span>
              </div>
              <el-table :data="mapSampleRows" size="mini" border max-height="320" style="width: 100%">
                <el-table-column width="46" align="center">
                  <template slot-scope="{row}">
                    <el-checkbox :value="row.checked" :disabled="taskForm.checkConfig.sampleTablesAll" @change="v => toggleSampleRow(row.src, v)" />
                  </template>
                </el-table-column>
                <el-table-column label="源表" prop="src" min-width="190" show-overflow-tooltip />
                <el-table-column label="目标表（可改）" min-width="200">
                  <template slot-scope="{row}">
                    <el-input v-model="tableCfgOf(row.src).tgtTable" size="mini" placeholder="留空=同名匹配" />
                  </template>
                </el-table-column>
                <el-table-column label="分批大小" width="130">
                  <template slot-scope="{row}">
                    <el-input v-model="tableCfgOf(row.src).batchSize" size="mini" placeholder="全局" />
                  </template>
                </el-table-column>
                <el-table-column label="表内分片" width="130">
                  <template slot-scope="{row}">
                    <el-input v-model="tableCfgOf(row.src).checkShards" size="mini" placeholder="全局" />
                  </template>
                </el-table-column>
                <el-table-column label="字段映射" width="120" align="center">
                  <template slot-scope="{row}">
                    <el-button type="text" size="mini" @click="openColumnDialog(row.src)">{{ columnLabelOf(row.src) }}</el-button>
                  </template>
                </el-table-column>
              </el-table>
            </div>
          </el-form-item>
          <el-form-item label="排除表">
            <el-select
              v-model="taskForm.checkConfig.excludeTables"
              multiple
              filterable
              clearable
              style="width: 100%"
              placeholder="选择要排除的表"
            >
              <el-option v-for="t in srcTableList" :key="t" :label="t" :value="t" />
            </el-select>
          </el-form-item>
          <el-form-item label="每表抽样行数">
            <el-input-number v-model="taskForm.checkConfig.sampleRows" :min="1" :max="1000000" style="width: 160px" />
            <el-checkbox v-model="taskForm.checkConfig.randomSample" style="margin-left: 16px">随机抽样（不勾=取前 N 行）</el-checkbox>
          </el-form-item>
        </template>

        <el-collapse style="margin-top: 8px">
          <el-collapse-item title="高级参数">
            <el-form-item label="分批大小">
              <el-input-number v-model="taskForm.checkConfig.batchSize" :min="10" :max="900" style="width: 160px" />
              <span class="tip-text">主键 IN 分批大小（Oracle 上限 1000，建议 500）</span>
            </el-form-item>
            <el-form-item label="并发数">
              <el-input-number v-model="taskForm.checkConfig.concurrency" :min="1" :max="32" style="width: 160px" />
              <span class="tip-text">同时对比的表数（每并发占 2 个数据库连接）</span>
            </el-form-item>
            <el-form-item label="表内并发">
              <el-input-number v-model="taskForm.checkConfig.checkShards" :min="1" :max="16" style="width: 160px" />
              <span class="tip-text">全量对比时单表分片并行数（1=串行）。仅单列数值主键且行数 ≥ 10 万的大表生效，其余自动串行；每分片占 2 个数据库连接</span>
            </el-form-item>
            <el-form-item label="">
              <el-checkbox v-model="taskForm.checkConfig.detailDiff">hash 不一致时逐列对比</el-checkbox>
              <el-checkbox v-model="taskForm.checkConfig.showFullDiff">报告输出差异行完整数据</el-checkbox>
              <el-checkbox v-model="taskForm.checkConfig.detectExtra">检测目标端增多行</el-checkbox>
            </el-form-item>
            <el-form-item label="差异阈值">
              <el-input-number v-model="taskForm.checkConfig.diffRowLimit" :min="0" :max="1000000" style="width: 160px" />
              <span class="tip-text">单表差异行数超过该值即中止该表对比（0=不限制），默认 1000</span>
            </el-form-item>
            <el-divider content-position="left">自动修复（需开启行内容对比；全量/抽样校验均可触发，修复时按主键全量定位）</el-divider>
            <el-form-item label="">
              <el-checkbox v-model="taskForm.checkConfig.autoRepair" :disabled="!taskForm.checkConfig.checkRowContent">校验后自动修复差异表</el-checkbox>
            </el-form-item>
            <el-form-item v-if="taskForm.checkConfig.autoRepair" label="修复轮数">
              <el-input-number v-model="taskForm.checkConfig.repairMaxRounds" :min="1" :max="10" style="width: 120px" />
              <span class="tip-text">修复+复检最大轮数（修复后自动复检，仍差异的表进入下一轮）</span>
            </el-form-item>
            <el-form-item v-if="taskForm.checkConfig.autoRepair" label="">
              <el-checkbox v-model="taskForm.checkConfig.repairDeleteExtra">以源为准删除目标端增多行（危险，默认关闭）</el-checkbox>
            </el-form-item>
            <el-form-item v-if="taskForm.checkConfig.autoRepair" label="修复参数">
              <span style="margin-right: 12px">批大小
                <el-input-number v-model="taskForm.checkConfig.repairBatchSize" :min="10" :max="900" style="width: 120px" />
              </span>
              <span>并发
                <el-input-number v-model="taskForm.checkConfig.repairConcurrency" :min="1" :max="8" style="width: 100px" />
              </span>
            </el-form-item>
          </el-collapse-item>
        </el-collapse>
      </el-form>
      <div slot="footer">
        <el-button @click="taskDialog = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="saveTask">保存</el-button>
      </div>
    </el-dialog>

    <!-- ==================== 字段映射弹窗（保存后才生效，未保存=同名映射） ==================== -->
    <el-dialog :title="'字段映射 - ' + colDlg.srcTable" :visible.sync="colDlg.visible" width="760px" append-to-body>
      <div style="margin-bottom: 8px">
        <el-button size="mini" type="primary" plain @click="autoMatchColumns">同名自动匹配</el-button>
        <el-button size="mini" @click="colDlg.rows.push({ srcColumn: '', tgtColumn: '' })">添加一行</el-button>
        <span class="tip-text">默认同名映射；匹配不上的目标字段留白，保存后该源列不参与对比与修复</span>
      </div>
      <el-table :data="colDlg.rows" size="mini" border max-height="380">
        <el-table-column label="源字段" min-width="220">
          <template slot-scope="{row}">
            <el-select v-model="row.srcColumn" filterable size="mini" placeholder="选择源字段" style="width: 100%">
              <el-option v-for="c in colDlg.srcCols" :key="c.name" :label="c.name + '（' + c.type + '）'" :value="c.name" />
            </el-select>
          </template>
        </el-table-column>
        <el-table-column label="目标字段" min-width="220">
          <template slot-scope="{row}">
            <el-select v-model="row.tgtColumn" filterable clearable size="mini" placeholder="留白=忽略该列" style="width: 100%">
              <el-option v-for="c in colDlg.tgtCols" :key="c.name" :label="c.name + '（' + c.type + '）'" :value="c.name" />
            </el-select>
          </template>
        </el-table-column>
        <el-table-column label="操作" width="70" align="center">
          <template slot-scope="{$index}">
            <el-button type="text" size="mini" style="color:#F56C6C" @click="colDlg.rows.splice($index, 1)">删除</el-button>
          </template>
        </el-table-column>
      </el-table>
      <div slot="footer">
        <el-button @click="colDlg.visible = false">取消（不保存维持同名映射）</el-button>
        <el-button type="primary" @click="saveColumnDialog">保存</el-button>
      </div>
    </el-dialog>

    <!-- ==================== 结果查看 ==================== -->
    <el-dialog :title="'校验结果 #' + (resultRun ? resultRun.id : '')" :visible.sync="resultDialog" fullscreen @close="stopResultPoll">
      <template v-if="resultRun">
        <!-- 进度 -->
        <el-alert v-if="resultRun.status === 'RUNNING'" type="warning" :closable="false" style="margin-bottom: 12px">
          <el-progress :percentage="runProgressPercent" style="width: 420px; display: inline-block" />
          <span style="margin-left: 12px">{{ resultRun.doneTables }}/{{ resultRun.totalTables || '?' }} 张表</span>
          <el-button type="danger" size="mini" style="margin-left: 16px" @click="cancelRun(resultRun)">取消执行</el-button>
        </el-alert>

        <!-- 汇总卡片 -->
        <el-row :gutter="12" style="margin-bottom: 12px">
          <el-col :span="3"><div class="stat-card"><div class="num">{{ resultRun.totalTables || 0 }}</div><div class="lbl">对比表总数</div></div></el-col>
          <el-col :span="3"><div class="stat-card ok"><div class="num">{{ resultRun.matchCount || 0 }}</div><div class="lbl">内容一致</div></div></el-col>
          <el-col :span="3"><div class="stat-card bad"><div class="num">{{ resultRun.diffCount || 0 }}</div><div class="lbl">内容差异</div></div></el-col>
          <el-col :span="3"><div class="stat-card warn"><div class="num">{{ resultRun.noPkCount || 0 }}</div><div class="lbl">无主键·仅行数</div></div></el-col>
          <el-col :span="3"><div class="stat-card bad"><div class="num">{{ resultRun.rowCountDiffCount || 0 }}</div><div class="lbl">行数不一致</div></div></el-col>
          <el-col :span="3"><div class="stat-card bad"><div class="num">{{ resultRun.errorCount || 0 }}</div><div class="lbl">错误</div></div></el-col>
          <el-col :span="4"><div class="stat-card"><div class="num">{{ resultRun.matchRate != null ? resultRun.matchRate + '%' : '-' }}</div><div class="lbl">一致率</div></div></el-col>
          <el-col :span="2">
            <div class="stat-card">
              <div class="num" style="font-size: 13px; padding-top: 14px">报告</div>
              <div class="lbl" style="padding: 0"><el-button type="text" size="mini" :disabled="!resultRun.reportPath" @click="downloadReport(resultRun)">下载</el-button></div>
            </div>
          </el-col>
        </el-row>

        <!-- 仅单端存在的表 -->
        <el-alert v-if="resultRun.onlyInSrc || resultRun.onlyInTgt" type="info" :closable="false" style="margin-bottom: 12px">
          <div v-if="resultRun.onlyInSrc">⚠️ 仅源端存在的表：{{ resultRun.onlyInSrc }}</div>
          <div v-if="resultRun.onlyInTgt">⚠️ 仅目标端存在的表：{{ resultRun.onlyInTgt }}</div>
        </el-alert>

        <!-- 表级明细 -->
        <div style="margin-bottom: 8px; text-align: right">
          <el-select
            v-model="resultQuery.contentStatus"
            size="mini"
            clearable
            placeholder="内容对比结果"
            style="width: 160px; margin-right: 8px"
            @change="filterByContentStatus"
          >
            <el-option label="一致" value="MATCH" />
            <el-option label="差异" value="DIFF" />
            <el-option label="差异过多·已中止" value="DIFF_OVERFLOW" />
            <el-option label="无主键·仅行数" value="NO_PK" />
            <el-option label="错误" value="ERROR" />
            <el-option label="跳过" value="SKIP" />
          </el-select>
          <el-button v-if="lastRepairBatchId && String(lastRepairRunId) === String(resultRun.id)" size="mini" type="warning" plain @click="showRepairProgress">修复进度</el-button>
        </div>
        <el-table v-loading="resultLoading" :data="tableResultList" border fit size="mini">
          <el-table-column label="源表" prop="srcTable" min-width="200" show-overflow-tooltip />
          <el-table-column label="目标表" prop="tgtTable" min-width="200" show-overflow-tooltip />
          <el-table-column label="模式" width="70" align="center">
            <template slot-scope="{row}">{{ modeName(row.checkMode) }}</template>
          </el-table-column>
          <el-table-column label="状态" width="80" align="center">
            <template slot-scope="{row}">
              <el-tag v-if="row.status === 'RUNNING'" type="primary" size="mini">对比中</el-tag>
              <el-tag v-else-if="row.status === 'PENDING'" type="info" size="mini">待对比</el-tag>
              <el-tag v-else-if="row.contentStatus === 'ERROR'" type="danger" size="mini">失败</el-tag>
              <el-tag v-else type="success" size="mini">完成</el-tag>
            </template>
          </el-table-column>
          <el-table-column label="主键" prop="pkColumns" min-width="130" show-overflow-tooltip>
            <template slot-scope="{row}">{{ row.pkColumns || '-' }}</template>
          </el-table-column>
          <el-table-column label="行数对比" width="150" align="center">
            <template slot-scope="{row}">
              {{ row.srcRows }} / {{ row.tgtRows }}
              <el-tag v-if="row.rowCountMatch === true" type="success" size="mini">一致</el-tag>
              <el-tag v-else-if="row.rowCountMatch === false" type="danger" size="mini">不一致</el-tag>
            </template>
          </el-table-column>
          <el-table-column label="内容对比采样" width="130" align="center">
            <template slot-scope="{row}">
              <span v-if="row.checkMode === 'count_only' || row.contentStatus === 'NO_PK'">未对比</span>
              <span v-else-if="row.status === 'RUNNING'">
                {{ row.sampledRows != null ? row.sampledRows : '-' }} /
                <span style="color:#409EFF;font-weight:600">{{ row.comparedRows || 0 }}</span>
              </span>
              <span v-else>{{ row.sampledRows }} 行 / 一致 {{ row.matchedRows }}</span>
            </template>
          </el-table-column>
          <el-table-column label="差异/缺失/增多" width="125" align="center">
            <template slot-scope="{row}">
              <span :style="{ color: (row.diffRows || row.missingRows || row.extraRows) > 0 ? '#F56C6C' : '#909399' }">
                {{ row.diffRows || 0 }} / {{ row.missingRows || 0 }} / {{ row.extraRows || 0 }}
              </span>
            </template>
          </el-table-column>
          <el-table-column label="已修复(改/增/删)" width="105" align="center">
            <template slot-scope="{row}">
              <span v-if="(row.repairedInsert || row.repairedUpdate || row.repairedDelete) > 0" style="color:#67C23A;font-weight:600">
                {{ row.repairedUpdate || 0 }} / {{ row.repairedInsert || 0 }} / {{ row.repairedDelete || 0 }}
              </span>
              <span v-else style="color:#909399">-</span>
            </template>
          </el-table-column>
          <el-table-column label="内容对比结果" width="150" align="center">
            <template slot-scope="{row}">
              <el-tag v-if="row.status === 'PENDING'" type="info" size="mini">待对比</el-tag>
              <el-tag v-else-if="row.status === 'RUNNING'" type="primary" size="mini">对比中</el-tag>
              <el-tag v-else-if="row.contentStatus === 'MATCH'" type="success" size="mini">✅ 一致</el-tag>
              <el-tag v-else-if="row.contentStatus === 'DIFF'" type="danger" size="mini">❌ 差异</el-tag>
              <el-tag v-else-if="row.contentStatus === 'DIFF_OVERFLOW'" type="danger" size="mini">差异过多·已中止</el-tag>
              <el-tag v-else-if="row.contentStatus === 'NO_PK'" type="warning" size="mini">⚠️ 无主键·仅行数</el-tag>
              <el-tag v-else-if="row.contentStatus === 'ERROR'" type="danger" size="mini">错误</el-tag>
              <el-tag v-else type="info" size="mini">跳过</el-tag>
            </template>
          </el-table-column>
          <el-table-column label="操作" width="130" align="center" fixed="right">
            <template slot-scope="{row}">
              <el-button v-if="row.diffSample" type="text" size="mini" @click="showDiff(row)">明细</el-button>
              <el-button
                v-if="canRepairRow(row) && resultRun.status === 'SUCCESS'"
                type="text"
                size="mini"
                style="color:#E6A23C"
                :disabled="repairing || resultLoading"
                @click="repairOneTable(row)"
              >修复</el-button>
            </template>
          </el-table-column>
        </el-table>
        <el-pagination
          style="margin-top:12px;text-align:right"
          background
          layout="total, prev, pager, next"
          :total="tableResultTotal"
          :current-page="resultQuery.pageNum"
          :page-size="resultQuery.pageSize"
          @current-change="p => { resultQuery.pageNum = p; loadTableResults() }"
        />
      </template>
    </el-dialog>

    <!-- ==================== 差异明细 ==================== -->
    <el-dialog :title="'差异明细 - ' + (diffTable || '')" :visible.sync="diffDialog" width="860px" top="6vh">
      <el-table :data="diffRows" border fit size="mini" max-height="480">
        <el-table-column label="类型" width="90" align="center">
          <template slot-scope="{row}">{{ diffTypeName(row.type) }}</template>
        </el-table-column>
        <el-table-column label="主键" prop="pk" min-width="160" show-overflow-tooltip />
        <el-table-column label="列" prop="column" width="140" show-overflow-tooltip />
        <el-table-column label="源值" prop="srcValue" min-width="160" show-overflow-tooltip />
        <el-table-column label="目标值" prop="tgtValue" min-width="160" show-overflow-tooltip />
      </el-table>
      <div class="tip-text" style="margin-top: 8px">该表共不一致 {{ diffStat.diffRows }} 行、目标端缺失 {{ diffStat.missingRows }} 行、目标端多余 {{ diffStat.extraRows }} 行；下方仅展示差异样本明细（上限 100 条，含已边查边修的数据）</div>
    </el-dialog>

    <!-- ==================== 手动修复 ==================== -->
    <el-dialog
      title="确认手动修复"
      :visible.sync="manualRepair.visible"
      width="540px"
      :close-on-click-modal="false"
      :close-on-press-escape="!repairing"
      :show-close="!repairing"
    >
      <div style="word-break: break-all">
        校验 #{{ manualRepair.runId }}：源表「{{ manualRepair.srcTable }}」→ 目标表「{{ manualRepair.tgtTable }}」
      </div>
      <p>
        本次校验发现：内容差异 {{ manualRepair.diffRows == null ? '未知' : manualRepair.diffRows }} 行，
        目标端缺失 {{ manualRepair.missingRows == null ? '未知' : manualRepair.missingRows }} 行，
        多余 {{ manualRepair.extraRows == null ? '未知' : manualRepair.extraRows }} 行。
      </p>
      <p>将以源表为准补齐和更新目标表，实际影响行数以修复时的数据为准。</p>
      <el-checkbox v-model="manualRepair.deleteExtra" :disabled="repairing">
        <span style="color:#F56C6C">同时删除目标端多余记录（不可撤销，默认关闭）</span>
      </el-checkbox>
      <div slot="footer">
        <el-button size="small" :disabled="repairing" @click="manualRepair.visible = false">取消</el-button>
        <el-button size="small" type="primary" :loading="repairing" @click="submitRepair">确认修复</el-button>
      </div>
    </el-dialog>

    <!-- ==================== 修复进度 ==================== -->
    <el-dialog :title="'修复进度 #' + (repairBatchId || '')" :visible.sync="repairDialog" width="820px" top="8vh" @close="stopRepairPoll">
      <el-alert type="info" :closable="false" style="margin-bottom: 12px">
        补充 {{ repairSummary.insertRows || 0 }} 行 · 修正 {{ repairSummary.updateRows || 0 }} 行 ·
        删除 {{ repairSummary.deleteRows || 0 }} 行
        <span v-if="repairActive" style="margin-left: 12px">批次执行中，每 2 秒自动刷新</span>
        <span v-else-if="repairSummary.active === false || repairList.length" style="margin-left: 12px">批次已结束</span>
      </el-alert>
      <el-table :data="repairList" border fit size="mini" max-height="420" :empty-text="repairEmptyText">
        <el-table-column label="源表" prop="srcTable" min-width="140" show-overflow-tooltip />
        <el-table-column label="目标表" prop="tgtTable" min-width="140" show-overflow-tooltip />
        <el-table-column label="状态" width="110" align="center">
          <template slot-scope="{row}">
            <el-tag v-if="row.status === 'RUNNING' || row.status === 'PENDING'" type="primary" size="mini">执行中</el-tag>
            <el-tag v-else-if="row.status === 'SUCCESS'" :type="row.recheckStatus === 'MATCH' ? 'success' : 'warning'" size="mini">
              {{ row.recheckStatus === 'MATCH' ? '已一致' : (row.recheckStatus === 'DIFF' ? '复检仍差异' : '待确认复检结果') }}
            </el-tag>
            <el-tag v-else-if="row.status === 'FAILED'" type="danger" size="mini">失败</el-tag>
            <el-tag v-else-if="row.status === 'CANCELED'" type="info" size="mini">已取消</el-tag>
            <el-tag v-else type="warning" size="mini">{{ row.status === 'SKIP_NOPK' ? '无主键·人工' : (row.status === 'SKIP_OVERFLOW' ? '差异过多·人工' : row.status) }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="进度" min-width="140">
          <template slot-scope="{row}">
            <el-progress
              :percentage="repairPct(row)"
              :stroke-width="8"
              :status="row.status === 'SUCCESS' ? 'success' : (row.status === 'FAILED' ? 'exception' : undefined)"
            />
            <span class="tip-text">已扫描 {{ (row.checkedRows || 0).toLocaleString() }} / {{ row.totalRows == null ? '?' : row.totalRows.toLocaleString() }} 行</span>
          </template>
        </el-table-column>
        <el-table-column label="轮次" prop="roundNo" width="60" align="center" />
        <el-table-column label="补充/修正/删除" width="130" align="center">
          <template slot-scope="{row}">{{ row.insertRows || 0 }} / {{ row.updateRows || 0 }} / {{ row.deleteRows || 0 }}</template>
        </el-table-column>
        <el-table-column label="复检差异" prop="recheckDiff" width="80" align="center" />
        <el-table-column label="说明" prop="errorMsg" min-width="160" show-overflow-tooltip />
      </el-table>
      <div slot="footer">
        <el-button v-if="repairActive" type="danger" size="mini" :disabled="repairCancelRequested" @click="cancelRepairBatch">{{ repairCancelRequested ? '正在停止' : '停止修复' }}</el-button>
        <el-button size="mini" @click="repairDialog = false">关闭</el-button>
      </div>
    </el-dialog>
  </div>
</template>

<script>
import * as checkApi from '@/api/data-check'
import { list as jdbcDsList } from '@/api/feige-jdbcDatasource'

const defaultConfig = () => ({
  checkTableCount: true,
  checkRowCount: true,
  checkRowContent: true,
  fullTables: [],
  fullTablesAll: false,
  sampleTables: [],
  sampleTablesAll: true,
  excludeTables: [],
  sampleRows: 1000,
  randomSample: true,
  batchSize: 500,
  concurrency: 6,
  detailDiff: true,
  showFullDiff: true,
  diffRowLimit: 1000,
  detectExtra: true,
  autoRepair: false,
  repairMaxRounds: 1,
  repairDeleteExtra: false,
  repairBatchSize: 500,
  repairConcurrency: 2,
  checkShards: 1
})

export default {
  name: 'DataCheck',
  data() {
    return {
      activeTab: 'task',
      // 数据源
      dsList: [],
      // 任务列表
      taskList: [],
      taskTotal: 0,
      taskLoading: false,
      taskQuery: { pageNum: 1, pageSize: 10, searchName: '' },
      // 执行历史
      runList: [],
      runTotal: 0,
      runLoading: false,
      runQuery: { pageNum: 1, pageSize: 10 },
      runPollTimer: null,
      // 任务编辑
      taskDialog: false,
      isEdit: false,
      saving: false,
      taskForm: this.emptyForm(),
      taskRules: {
        taskName: [{ required: true, message: '请输入任务名', trigger: 'blur' }],
        srcDsId: [{ required: true, message: '请选择源数据源', trigger: 'change' }],
        srcSchema: [{ required: true, message: '请选择源 Schema', trigger: 'change' }],
        tgtDsId: [{ required: true, message: '请选择目标数据源', trigger: 'change' }],
        tgtSchema: [{ required: true, message: '请选择目标库', trigger: 'change' }]
      },
      srcSchemaList: [],
      dbList: [],
      srcTableList: [],
      tgtTableList: [],
      fullTableFilter: '',
      sampleTableFilter: '',
      // 字段映射弹窗状态
      colDlg: {
        visible: false,
        srcTable: '',
        rows: [],
        srcCols: [],
        tgtCols: []
      },
      // 结果查看
      resultDialog: false,
      resultRun: null,
      resultLoading: false,
      tableResultList: [],
      tableResultTotal: 0,
      resultQuery: { pageNum: 1, pageSize: 20, contentStatus: '' },
      resultPollTimer: null,
      // 差异明细
      diffDialog: false,
      diffRows: [],
      diffTable: '',
      diffStat: { diffRows: 0, missingRows: 0 },
      // 修复
      manualRepair: { visible: false, deleteExtra: false },
      repairing: false,
      repairDialog: false,
      repairBatchId: null,
      lastRepairBatchId: null,
      lastRepairRunId: null,
      repairList: [],
      repairSummary: {},
      repairCancelRequested: false,
      repairPollTimer: null,
      repairPollVersion: 0,
      repairPollEmptyCount: 0
    }
  },
  computed: {
    srcDsList() {
      return this.dsList.filter(d => d.datasource === 'oracle' || d.datasource === 'mysql')
    },
    tgtDsList() {
      return this.dsList.filter(d => d.datasource === 'mysql')
    },
    hasRunningRun() {
      return this.runList.some(r => r.status === 'RUNNING')
    },
    repairActive() {
      const { active, running } = this.repairSummary
      return typeof active === 'boolean' ? active : running > 0
    },
    repairEmptyText() {
      if (this.repairActive) return '批次执行中，等待修复记录…'
      if (this.repairSummary.active === false) return '未生成修复记录，请核对校验结果'
      if (this.repairPollEmptyCount > 15) return '无法确认执行状态，请重新打开修复进度'
      return '正在获取修复进度…'
    },
    runProgressPercent() {
      if (!this.resultRun || !this.resultRun.totalTables) return 0
      return Math.min(100, Math.round((this.resultRun.doneTables || 0) * 100 / this.resultRun.totalTables))
    },
    /** 全量表映射行：源端全部表（搜索过滤后），checked=是否纳入全量对比 */
    mapRows() {
      const cfg = this.taskForm.checkConfig || {}
      const fulls = cfg.fullTables || []
      const kw = (this.fullTableFilter || '').toUpperCase()
      let list = this.srcTableList || []
      if (kw) {
        list = list.filter(t => t.toUpperCase().includes(kw))
      }
      return list.map(t => ({
        src: t,
        checked: cfg.fullTablesAll || fulls.includes(t)
      }))
    },
    /** 抽样表映射行 */
    mapSampleRows() {
      const cfg = this.taskForm.checkConfig || {}
      const samples = cfg.sampleTables || []
      const kw = (this.sampleTableFilter || '').toUpperCase()
      let list = this.srcTableList || []
      if (kw) {
        list = list.filter(t => t.toUpperCase().includes(kw))
      }
      return list.map(t => ({
        src: t,
        checked: cfg.sampleTablesAll || samples.includes(t)
      }))
    }
  },
  created() {
    this.loadTasks()
    this.loadDs()
  },
  beforeDestroy() {
    this.stopRunPoll()
    this.stopResultPoll()
    this.stopRepairPoll()
  },
  methods: {
    /** 表映射行（懒创建，保证响应式）；目标表留空=同名匹配 */
    tableCfgOf(srcTable) {
      const list = this.taskForm.tableConfigs
      let row = list.find(x => x.srcTable === srcTable)
      if (!row) {
        row = { srcTable, tgtTable: '', batchSize: null, checkShards: null }
        list.push(row)
      }
      return row
    },
    /** 单行勾选/取消（全部表开启时禁用） */
    toggleFullRow(src, v) {
      const fulls = (this.taskForm.checkConfig.fullTables || []).slice()
      const i = fulls.indexOf(src)
      if (v && i < 0) fulls.push(src)
      if (!v && i >= 0) fulls.splice(i, 1)
      this.taskForm.checkConfig.fullTables = fulls
    },
    /** 抽样单行勾选/取消（全部表开启时禁用） */
    toggleSampleRow(src, v) {
      const samples = (this.taskForm.checkConfig.sampleTables || []).slice()
      const i = samples.indexOf(src)
      if (v && i < 0) samples.push(src)
      if (!v && i >= 0) samples.splice(i, 1)
      this.taskForm.checkConfig.sampleTables = samples
    },
    /** 重新拉取源端表清单 */
    refreshSrcTables() {
      if (!this.taskForm.srcDsId || !this.taskForm.srcSchema) {
        this.$message.warning('请先选择源数据源与源 Schema')
        return
      }
      this.loadSrcTables()
    },
    /** 保存前清洗：目标表留空/同名不落库，参数空不落库；字段映射保留；整行无意义则移除 */
    cleanTableConfigs() {
      const out = []
      for (const row of (this.taskForm.tableConfigs || [])) {
        const bs = parseInt(row.batchSize, 10)
        const cs = parseInt(row.checkShards, 10)
        const tgt = (row.tgtTable || '').trim()
        const item = { srcTable: row.srcTable }
        if (tgt && tgt.toLowerCase() !== (row.srcTable || '').toLowerCase()) {
          item.tgtTable = tgt
        }
        if (!isNaN(bs) && bs > 0) item.batchSize = bs
        if (!isNaN(cs) && cs > 0) item.checkShards = cs
        if (row.columns && row.columns.length) {
          item.columns = row.columns
        }
        if (item.tgtTable || item.batchSize || item.checkShards || item.columns) {
          out.push(item)
        }
      }
      this.taskForm.tableConfigs = out
    },
    emptyForm() {
      return {
        id: null,
        taskName: '',
        srcDsId: null,
        srcSchema: '',
        tgtDsId: null,
        tgtSchema: '',
        checkConfig: defaultConfig(),
        tableConfigs: []
      }
    },
    // ============ 加载 ============
    loadDs() {
      jdbcDsList({ current: 1, size: 200 }).then(response => {
        this.dsList = response.records || []
      })
    },
    loadTasks() {
      this.taskLoading = true
      checkApi.taskPage(this.taskQuery).then(response => {
        const data = response || {}
        this.taskList = data.records || []
        this.taskTotal = data.total || 0
      }).finally(() => { this.taskLoading = false })
    },
    loadRuns() {
      this.runLoading = true
      checkApi.runPage(this.runQuery).then(response => {
        const data = response || {}
        this.runList = data.records || []
        this.runTotal = data.total || 0
        this.scheduleRunPoll()
      }).finally(() => { this.runLoading = false })
    },
    onTabChange() {
      if (this.activeTab === 'run') {
        this.loadRuns()
        if (this.taskList.length === 0) this.loadTasks()
      }
      if (this.activeTab === 'task') {
        this.stopRunPoll()
      }
    },
    scheduleRunPoll() {
      this.stopRunPoll()
      if (this.hasRunningRun && this.activeTab === 'run') {
        this.runPollTimer = setInterval(() => this.loadRuns(), 5000)
      }
    },
    stopRunPoll() {
      if (this.runPollTimer) {
        clearInterval(this.runPollTimer)
        this.runPollTimer = null
      }
    },
    // ============ 任务编辑 ============
    openCreate() {
      this.taskForm = this.emptyForm()
      this.isEdit = false
      this.srcSchemaList = []
      this.dbList = []
      this.srcTableList = []
      this.taskDialog = true
    },
    openEdit(row) {
      checkApi.taskDetail(row.id).then(response => {
        const t = response
        if (!t) return
        let cfg = {}
        try { cfg = JSON.parse(t.checkConfig) || {} } catch (e) { cfg = {} }
        let tcfg = []
        try { tcfg = JSON.parse(t.tableConfig) || [] } catch (e) { tcfg = [] }
        this.taskForm = {
          id: t.id,
          taskName: t.taskName,
          srcDsId: t.srcDsId,
          srcSchema: t.srcSchema,
          tgtDsId: t.tgtDsId,
          tgtSchema: t.tgtSchema,
          checkConfig: Object.assign(defaultConfig(), cfg),
          tableConfigs: tcfg
        }
        this.isEdit = true
        this.taskDialog = true
        // 编辑态回显：只拉下拉清单与表清单，不清空已保存的 schema/勾选/表映射
        this.srcSchemaList = []
        this.dbList = []
        this.srcTableList = []
        this.tgtTableList = []
        if (this.taskForm.srcDsId) {
          checkApi.getSchemas({ srcDsId: this.taskForm.srcDsId }).then(r => {
            this.srcSchemaList = r || []
          })
        }
        if (this.taskForm.tgtDsId) {
          checkApi.getDatabases({ tgtDsId: this.taskForm.tgtDsId }).then(r => {
            this.dbList = r || []
          })
        }
        this.loadSrcTables()
      })
    },
    saveTask() {
      this.$refs.taskForm.validate(valid => {
        if (!valid) return
        if (this.taskForm.srcDsId === this.taskForm.tgtDsId &&
          this.taskForm.srcSchema === this.taskForm.tgtSchema) {
          this.$message.error('源与目标相同（数据源和库一致），无需校验')
          return
        }
        this.saving = true
        this.cleanTableConfigs()
        const req = this.isEdit ? checkApi.updateTask(this.taskForm) : checkApi.createTask(this.taskForm)
        req.then(() => {
          this.$message.success(this.isEdit ? '更新成功' : '创建成功')
          this.taskDialog = false
          this.loadTasks()
        }).finally(() => { this.saving = false })
      })
    },
    removeTask(row) {
      this.$confirm(`删除任务「${row.taskName}」？执行历史与结果将一并删除`, '提示', { type: 'warning' }).then(() => {
        checkApi.deleteTask(row.id).then(() => {
          this.$message.success('删除成功')
          this.loadTasks()
        })
      }).catch(() => {})
    },
    // ============ 执行 ============
    runTask(row) {
      this.$confirm(`执行校验任务「${row.taskName}」？`, '提示', { type: 'info' }).then(() => {
        checkApi.startRun(row.id).then(response => {
          this.$message.success('已启动，runId=' + response)
          this.activeTab = 'run'
          this.runQuery.pageNum = 1
          this.loadRuns()
        })
      }).catch(() => {})
    },
    viewTaskRuns(row) {
      this.runQuery.taskId = row.id
      this.runQuery.pageNum = 1
      this.activeTab = 'run'
      this.loadRuns()
    },
    cancelRun(row) {
      this.$confirm('取消该次校验执行？已完成表的结果会保留', '提示', { type: 'warning' }).then(() => {
        checkApi.cancelRun(row.id).then(() => {
          this.$message.success('已发起取消')
          this.loadRuns()
        })
      }).catch(() => {})
    },
    // ============ 结果查看 ============
    viewResult(row) {
      this.resultRun = Object.assign({}, row)
      this.tableResultList = []
      this.tableResultTotal = 0
      this.resultQuery = { pageNum: 1, pageSize: 20, contentStatus: '' }
      this.resultDialog = true
      this.loadTableResults()
      this.pollResult()
    },
    pollResult() {
      this.stopResultPoll()
      if (this.resultRun && this.resultRun.status === 'RUNNING') {
        this.resultPollTimer = setInterval(() => {
          checkApi.runProgress(this.resultRun.id).then(response => {
            const run = response
            if (run && this.resultDialog && String(run.id) === String(this.resultRun.id)) {
              this.resultRun = run
              // RUNNING 期间同步刷新表级明细（状态/已完成对比行数动态变化）
              this.loadTableResults()
              if (run.status !== 'RUNNING') {
                this.stopResultPoll()
              }
            }
          })
        }, 3000)
      }
    },
    stopResultPoll() {
      if (this.resultPollTimer) {
        clearInterval(this.resultPollTimer)
        this.resultPollTimer = null
      }
    },
    loadTableResults() {
      this.resultLoading = true
      const params = {
        runId: this.resultRun.id,
        pageNum: this.resultQuery.pageNum,
        pageSize: this.resultQuery.pageSize
      }
      if (this.resultQuery.contentStatus) {
        params.status = this.resultQuery.contentStatus
      }
      checkApi.tableResults(params).then(response => {
        if (String(params.runId) !== String(this.resultRun.id)) return
        const data = response || {}
        this.tableResultList = data.records || []
        this.tableResultTotal = data.total || 0
      }).finally(() => {
        if (String(params.runId) === String(this.resultRun.id)) this.resultLoading = false
      })
    },
    filterByContentStatus() {
      this.resultQuery.pageNum = 1
      this.loadTableResults()
    },
    showDiff(row) {
      try {
        this.diffRows = JSON.parse(row.diffSample) || []
      } catch (e) {
        this.diffRows = []
      }
      this.diffTable = row.srcTable
      this.diffStat = { diffRows: row.diffRows || 0, missingRows: row.missingRows || 0, extraRows: row.extraRows || 0 }
      this.diffDialog = true
    },
    downloadReport(row) {
      checkApi.downloadReport(row.id).then(blob => {
        const url = window.URL.createObjectURL(new Blob([blob]))
        const link = document.createElement('a')
        link.href = url
        link.download = 'data_check_run_' + row.id + '.txt'
        link.click()
        window.URL.revokeObjectURL(url)
      })
    },
    // ============ 差异修复 ============
    canRepairRow(row) {
      return row.status === 'DONE' && (row.contentStatus === 'DIFF' || row.contentStatus === 'DIFF_OVERFLOW' ||
        (row.contentStatus === 'MATCH' && row.rowCountMatch === false))
    },
    repairOneTable(row) {
      if (this.repairing) return
      const run = this.resultRun || {}
      const { runId, srcTable, tgtTable, diffRows, missingRows, extraRows } = row || {}
      if (!run.taskId || !run.id || !runId || String(runId) !== String(run.id) ||
        typeof srcTable !== 'string' || !srcTable.trim() || typeof tgtTable !== 'string' || !tgtTable.trim()) {
        this.$message.warning('校验执行 ID 或表映射缺失、与当前结果不符，请重新校验后再修复')
        return
      }
      // 只使用所选校验行的原始映射，不从任务配置推断目标表或继承删除选项。
      this.manualRepair = {
        visible: true, taskId: run.taskId, runId, srcTable, tgtTable,
        diffRows, missingRows, extraRows, deleteExtra: false
      }
    },
    async submitRepair() {
      const repair = this.manualRepair
      if (!repair.visible || this.repairing) return
      const { taskId, runId, srcTable, tgtTable } = repair
      const deleteExtra = repair.deleteExtra === true
      this.repairing = true
      try {
        if (deleteExtra) {
          try {
            await this.$confirm(
              `校验 #${runId}：将从目标表「${tgtTable}」删除源表「${srcTable}」中不存在的记录。此操作不可撤销，确认删除并修复？`,
              '二次确认：删除目标端多余记录',
              { type: 'warning', confirmButtonText: '确认删除并修复', cancelButtonText: '取消', closeOnClickModal: false }
            )
          } catch (e) {
            return
          }
        }
        const run = this.resultRun || {}
        if (!repair.visible || !this.resultDialog || run.taskId !== taskId || String(run.id) !== String(runId)) {
          this.$message.warning('当前校验结果已变更，请重新校验后再修复')
          return
        }
        const batchId = await checkApi.startRepair(taskId, {
          tables: [srcTable], runId, deleteExtra, confirmDeleteExtra: deleteExtra
        })
        repair.visible = false
        this.lastRepairBatchId = batchId
        this.lastRepairRunId = runId
        this.repairCancelRequested = false
        this.showRepairProgress()
        this.$message.success('修复已启动')
      } finally {
        repair.deleteExtra = false
        this.repairing = false
      }
    },
    /** 修复进度百分比（已扫描/总行数） */
    repairPct(row) {
      if (!row.totalRows) return row.status === 'SUCCESS' ? 100 : 0
      return Math.min(100, Math.round((row.checkedRows || 0) * 100 / row.totalRows))
    },
    /** 回看最近一次修复进度 */
    showRepairProgress() {
      if (!this.lastRepairBatchId) return
      this.stopRepairPoll()
      this.repairBatchId = this.lastRepairBatchId
      this.repairSummary = {}
      this.repairList = []
      this.repairPollEmptyCount = 0
      this.repairDialog = true
      this.loadRepairProgress()
    },
    loadRepairProgress() {
      if (!this.repairDialog || !this.repairBatchId) return
      const version = this.repairPollVersion
      return checkApi.repairProgress(this.repairBatchId).then(response => {
        if (!this.repairDialog || version !== this.repairPollVersion) return
        const data = response || {}
        this.repairList = data.records || []
        this.repairSummary = data
        if (this.repairActive) {
          // 等待首条修复记录或复检期间，running 可能为 0，仍应允许停止。
          this.repairPollEmptyCount = 0
          this.scheduleRepairPoll()
        } else if (data.active == null && !this.repairList.length) {
          // 兼容旧接口：没有批次状态且记录为空时，不推断成功。
          if (++this.repairPollEmptyCount <= 15) this.scheduleRepairPoll()
        } else {
          this.stopRepairPoll()
          if (this.resultDialog && String(this.resultRun.id) === String(this.lastRepairRunId)) this.loadTableResults()
        }
      }).catch(() => {
        if (this.repairDialog && version === this.repairPollVersion) this.scheduleRepairPoll()
      })
    },
    scheduleRepairPoll() {
      if (this.repairPollTimer) return
      this.repairPollTimer = setTimeout(() => {
        this.repairPollTimer = null
        this.loadRepairProgress()
      }, 2000)
    },
    stopRepairPoll() {
      this.repairPollVersion++
      clearTimeout(this.repairPollTimer)
      this.repairPollTimer = null
    },
    cancelRepairBatch() {
      if (!this.repairActive || this.repairCancelRequested) return
      const batchId = this.repairBatchId
      this.repairCancelRequested = true
      return checkApi.cancelRepair(batchId).then(() => {
        this.$message.success('已发出停止请求，请等待批次结束')
      }).catch(() => {
        if (this.repairBatchId === batchId) this.repairCancelRequested = false
      })
    },
    // ============ 联动 ============
    onSrcDsChange() {
      this.taskForm.srcSchema = ''
      this.srcSchemaList = []
      this.srcTableList = []
      if (!this.taskForm.srcDsId) return
      checkApi.getSchemas({ srcDsId: this.taskForm.srcDsId }).then(response => {
        this.srcSchemaList = response || []
      })
    },
    onTgtDsChange() {
      this.taskForm.tgtSchema = ''
      this.dbList = []
      if (!this.taskForm.tgtDsId) return
      checkApi.getDatabases({ tgtDsId: this.taskForm.tgtDsId }).then(response => {
        this.dbList = response || []
      })
    },
    /** 源 Schema 变更：旧表勾选/表映射/字段映射全部失效，清空后重拉表清单 */
    onSrcSchemaChange() {
      this.taskForm.checkConfig.fullTables = []
      this.taskForm.checkConfig.sampleTables = []
      this.taskForm.tableConfigs = []
      this.loadSrcTables()
    },
    loadSrcTables() {
      this.srcTableList = []
      if (!this.taskForm.srcDsId || !this.taskForm.srcSchema) return
      checkApi.getTables({ srcDsId: this.taskForm.srcDsId, schema: this.taskForm.srcSchema }).then(response => {
        this.srcTableList = response || []
        this.loadTgtTables()
      })
    },
    /** 目标端表清单（同名预填建议值） */
    loadTgtTables() {
      this.tgtTableList = []
      if (!this.taskForm.tgtDsId || !this.taskForm.tgtSchema) return
      checkApi.getTgtTables({ tgtDsId: this.taskForm.tgtDsId, database: this.taskForm.tgtSchema }).then(response => {
        this.tgtTableList = response || []
        this.applyTgtSuggestions()
      })
    },
    /** 同名（忽略大小写）匹配预填：只填空值行，已手改的不覆盖 */
    applyTgtSuggestions() {
      if (!this.tgtTableList.length) return
      const lower = this.tgtTableList.map(t => t.toLowerCase())
      for (const t of this.srcTableList) {
        const row = this.taskForm.tableConfigs.find(x => x.srcTable === t)
        if (row && !row.tgtTable) {
          const i = lower.indexOf(t.toLowerCase())
          if (i >= 0) {
            // $set：回显行可能没有 tgtTable 属性，直接赋值 Vue2 侦测不到，界面不刷新
            this.$set(row, 'tgtTable', this.tgtTableList[i])
          }
        }
      }
    },
    /** 该表的目标表名（配置优先，其次同名匹配，最后同名小写） */
    tgtNameOf(src) {
      const row = this.taskForm.tableConfigs.find(x => x.srcTable === src)
      if (row && row.tgtTable) {
        return row.tgtTable
      }
      const lower = this.tgtTableList.map(t => t.toLowerCase())
      const i = lower.indexOf(src.toLowerCase())
      return i >= 0 ? this.tgtTableList[i] : src.toLowerCase()
    },
    /** 字段映射按钮文案：未保存=同名映射，已保存=N 对 */
    columnLabelOf(src) {
      const row = this.taskForm.tableConfigs.find(x => x.srcTable === src)
      const n = row && row.columns ? row.columns.length : 0
      return n > 0 ? n + ' 对' : '同名映射'
    },
    // ============ 字段映射弹窗 ============
    openColumnDialog(src) {
      this.colDlg = {
        visible: true,
        srcTable: src,
        rows: [],
        srcCols: [],
        tgtCols: []
      }
      const row = this.taskForm.tableConfigs.find(x => x.srcTable === src)
      if (row && row.columns && row.columns.length) {
        this.colDlg.rows = row.columns.map(c => ({ srcColumn: c.srcColumn, tgtColumn: c.tgtColumn }))
      }
      const p1 = checkApi.getColumns({ datasourceId: this.taskForm.srcDsId, schema: this.taskForm.srcSchema, table: src })
      const p2 = checkApi.getColumns({
        datasourceId: this.taskForm.tgtDsId,
        schema: this.taskForm.tgtSchema,
        table: this.tgtNameOf(src)
      })
      Promise.all([p1, p2]).then(([s, t]) => {
        this.colDlg.srcCols = s || []
        this.colDlg.tgtCols = t || []
      }).catch(() => {})
    },
    /** 同名自动匹配：目标端没有同名的源字段目标列留白 */
    autoMatchColumns() {
      if (!this.colDlg.srcCols.length) {
        this.$message.warning('源字段清单未加载')
        return
      }
      const lower = this.colDlg.tgtCols.map(c => c.name.toLowerCase())
      this.colDlg.rows = this.colDlg.srcCols.map(sc => {
        const i = lower.indexOf(sc.name.toLowerCase())
        return { srcColumn: sc.name, tgtColumn: i >= 0 ? this.colDlg.tgtCols[i].name : '' }
      })
    },
    /** 保存字段映射（不保存关闭=维持同名映射） */
    saveColumnDialog() {
      const rows = this.colDlg.rows
        .filter(r => r.srcColumn && r.srcColumn.trim())
        .map(r => ({ srcColumn: r.srcColumn.trim(), tgtColumn: (r.tgtColumn || '').trim() }))
      const row = this.tableCfgOf(this.colDlg.srcTable)
      // $set：Vue2 侦测不到新增属性，直接赋值列不刷新
      this.$set(row, 'columns', rows.length ? rows : null)
      this.colDlg.visible = false
    },
    // ============ 展示 ============
    configOf(row) {
      try { return Object.assign(defaultConfig(), JSON.parse(row.checkConfig) || {}) } catch (e) { return defaultConfig() }
    },
    dsNameOf(id) {
      const ds = this.dsList.find(d => d.id === id)
      return ds ? ds.datasourceName : ('#' + id)
    },
    dsTypeOf(id) {
      const ds = this.dsList.find(d => d.id === id)
      return ds ? ds.datasource : ''
    },
    taskNameOf(id) {
      const t = this.taskList.find(t => t.id === id)
      return t ? t.taskName : ('任务' + id)
    },
    modeName(mode) {
      if (mode === 'full') return '全量'
      if (mode === 'sample') return '抽样'
      if (mode === 'count_only') return '仅行数'
      return mode || '-'
    },
    diffTypeName(type) {
      if (type === 'missing') return '缺失行'
      if (type === 'value_diff') return '列值差异'
      if (type === 'hash_diff') return '行hash差异'
      if (type === 'row_count_diff') return '行数不一致'
      if (type === 'extra') return '目标端多余'
      return type
    }
  }
}
</script>

<style scoped>
.filter-container { margin-bottom: 12px; }
.filter-item { margin-right: 8px; }
.tip-text { color: #909399; font-size: 12px; margin-left: 8px; }
.stat-card {
  border: 1px solid #EBEEF5;
  border-radius: 6px;
  text-align: center;
  padding: 8px 0;
  background: #fff;
}
.stat-card .num { font-size: 22px; font-weight: 600; color: #303133; }
.stat-card .lbl { font-size: 12px; color: #909399; padding: 0 4px; }
.stat-card.ok .num { color: #67C23A; }
.stat-card.bad .num { color: #F56C6C; }
.stat-card.warn .num { color: #E6A23C; }
</style>
