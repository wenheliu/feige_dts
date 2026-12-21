<template>
  <div class="app-container">
    <el-tabs v-model="activeTab" @tab-click="onTabChange">
      <!-- ================= 任务 ================= -->
      <el-tab-pane label="任务" name="task">
        <div class="filter-container">
          <el-input v-model="taskQuery.searchName" placeholder="任务名" style="width: 200px; margin-right: 8px" clearable @keyup.enter.native="searchTasks" @clear="searchTasks" />
          <el-button type="primary" icon="el-icon-search" @click="searchTasks">搜索</el-button>
          <el-button type="primary" icon="el-icon-plus" @click="openCreate">新建任务</el-button>
        </div>
        <el-table v-loading="taskLoading" :data="taskList" border>
          <el-table-column label="任务名" prop="taskName" min-width="140" show-overflow-tooltip />
          <el-table-column label="方向" width="150">
            <template slot-scope="{row}">
              <el-tag size="mini" :type="dsTypeOf(row.srcDsId) === 'oracle' ? 'warning' : 'primary'">
                {{ dsTypeOf(row.srcDsId) === 'oracle' ? 'Oracle → MySQL' : 'MySQL → Oracle' }}
              </el-tag>
            </template>
          </el-table-column>
          <el-table-column label="源端" min-width="150" show-overflow-tooltip>
            <template slot-scope="{row}">{{ dsNameOf(row.srcDsId) }} / {{ row.srcSchema }}</template>
          </el-table-column>
          <el-table-column label="目标端" min-width="150" show-overflow-tooltip>
            <template slot-scope="{row}">{{ dsNameOf(row.tgtDsId) }} / {{ row.tgtSchema }}</template>
          </el-table-column>
          <el-table-column label="模式" width="170">
            <template slot-scope="{row}">
              <el-tag size="mini">{{ row.syncMode === 'FULL' ? '全量' : row.syncMode === 'INCREMENTAL' ? '增量' : '全量+增量' }}</el-tag>
              <el-tag size="mini" type="info" style="margin-left: 4px">{{ row.readMode === 'SNAPSHOT' ? '快照读' : '普通读' }}</el-tag>
            </template>
          </el-table-column>
          <el-table-column label="表数" width="60" align="center">
            <template slot-scope="{row}">{{ mappingCount(row) }}</template>
          </el-table-column>
          <el-table-column label="增量水位" width="160">
            <template slot-scope="{row}">
              <span v-if="row.lastScn">SCN {{ row.lastScn.toLocaleString() }}</span>
              <span v-else>-</span>
            </template>
          </el-table-column>
          <el-table-column label="操作" width="280" fixed="right">
            <template slot-scope="{row}">
              <el-tooltip v-if="row.terminated === 1" :content="'任务已终止，增量已应用到 SCN ' + (row.lastScn || '-')" placement="top">
                <el-button size="mini" type="info" disabled>已终止</el-button>
              </el-tooltip>
              <el-button v-else size="mini" type="primary" @click="startRun(row)">执行</el-button>
              <el-button size="mini" @click="openEdit(row)" :disabled="row.terminated === 1">编辑</el-button>
              <el-button size="mini" @click="openCopy(row)">复制</el-button>
              <el-button size="mini" type="text" @click="viewTaskRuns(row)">历史</el-button>
              <el-button size="mini" type="text" class="danger-text" @click="delTask(row)">删除</el-button>
            </template>
          </el-table-column>
        </el-table>
        <el-pagination background layout="total, prev, pager, next" :total="taskTotal"
          :current-page="taskQuery.pageNum" :page-size="taskQuery.pageSize"
          @current-change="p => { taskQuery.pageNum = p; loadTasks() }" />
      </el-tab-pane>

      <!-- ================= 执行历史 ================= -->
      <el-tab-pane label="执行历史" name="run">
        <el-table v-loading="runLoading" :data="runList" border>
          <el-table-column label="ID" prop="id" width="70" />
          <el-table-column label="任务" min-width="120" show-overflow-tooltip>
            <template slot-scope="{row}">{{ taskNameOf(row.taskId) }}</template>
          </el-table-column>
          <el-table-column label="类型" width="70">
            <template slot-scope="{row}">{{ row.mode === 'full' ? '全量' : (row.mode === 'retry' ? '重跑' : '增量') }}</template>
          </el-table-column>
          <el-table-column label="状态" width="90">
            <template slot-scope="{row}">
              <el-tag size="mini" :type="runStatusType(row.status)">{{ runStatusName(row.status) }}</el-tag>
            </template>
          </el-table-column>
          <el-table-column label="表进度" width="110">
            <template slot-scope="{row}">{{ row.doneTables || 0 }} / {{ row.totalTables || 0 }}（成功 {{ row.successTables || 0 }}<template v-if="row.failedTables">，失败 {{ row.failedTables }}</template>）</template>
          </el-table-column>
          <el-table-column label="迁移行数" width="130">
            <template slot-scope="{row}">
              <span v-if="row.mode === 'incr'">+{{ (row.insertedRows || 0).toLocaleString() }} / ~{{ (row.updatedRows || 0).toLocaleString() }} / -{{ (row.deletedRows || 0).toLocaleString() }}</span>
              <span v-else>{{ (row.totalRows || 0).toLocaleString() }}</span>
            </template>
          </el-table-column>
          <el-table-column label="水位（增量衔接）" width="180" show-overflow-tooltip>
            <template slot-scope="{row}">
              <span v-if="row.startScn">SCN {{ row.startScn }}<template v-if="row.mode === 'incr' && row.endScn"> → {{ row.endScn }}</template></span>
              <span v-else-if="runBinlogOf(row)">binlog {{ runBinlogOf(row) }}</span>
              <span v-else>-</span>
            </template>
          </el-table-column>
          <el-table-column label="开始时间" width="150">
            <template slot-scope="{row}">{{ fmtTime(row.startTime) }}</template>
          </el-table-column>
          <el-table-column label="耗时" width="90">
            <template slot-scope="{row}">{{ fmtDuration(row.startTime, row.endTime) }}</template>
          </el-table-column>
          <el-table-column label="操作" width="200" fixed="right">
            <template slot-scope="{row}">
              <el-button size="mini" @click="viewProgress(row)">表级进度</el-button>
              <el-button v-if="row.status === 'RUNNING'" size="mini" type="danger"
                @click="cancelRun(row)">{{ row.mode === 'incr' ? '暂停' : '取消' }}</el-button>
              <el-button v-if="row.status === 'RUNNING' && row.mode === 'incr'" size="mini" type="danger" plain
                @click="terminateRun(row)">终止</el-button>
              <el-button v-if="row.status === 'PAUSED'" size="mini" type="primary"
                @click="resumeRun(row)">启动</el-button>
              <el-button v-if="row.status === 'PAUSED'" size="mini" type="danger" plain
                @click="terminateRun(row)">终止</el-button>
            </template>
          </el-table-column>
        </el-table>
        <el-pagination background layout="total, prev, pager, next" :total="runTotal"
          :current-page="runQuery.pageNum" :page-size="runQuery.pageSize"
          @current-change="p => { runQuery.pageNum = p; loadRuns() }" />
      </el-tab-pane>
    </el-tabs>

    <!-- ================= 任务对话框 ================= -->
    <el-dialog :title="isEdit ? '编辑任务' : '新建任务'" :visible.sync="taskDialog" width="980px" top="5vh">
      <el-form ref="taskForm" :model="form" label-width="120px" size="small">
        <el-form-item label="任务名" required>
          <el-input v-model="form.taskName" placeholder="任务名" style="width: 360px" />
        </el-form-item>
        <el-form-item label="源数据源" required>
          <el-select v-model="form.srcDsId" filterable placeholder="选择源数据源（正向=Oracle，反向=MySQL）" style="width: 360px" @change="onSrcDsChange">
            <el-option v-for="d in dsList" :key="d.id" :label="d.datasourceName + '（' + d.datasource + '）'" :value="d.id" />
          </el-select>
        </el-form-item>
        <el-form-item label="源库" required>
          <el-select v-model="form.srcSchema" filterable placeholder="选择源库" style="width: 360px" :disabled="!form.srcDsId" @change="onSrcSchemaChange">
            <el-option v-for="s in srcSchemas" :key="s" :label="s" :value="s" />
          </el-select>
        </el-form-item>
        <el-form-item label="目标数据源" required>
          <el-select v-model="form.tgtDsId" filterable placeholder="选择目标数据源" style="width: 360px" @change="onTgtDsChange">
            <el-option v-for="d in dsList" :key="d.id" :label="d.datasourceName + '（' + d.datasource + '）'" :value="d.id" />
          </el-select>
        </el-form-item>
        <el-form-item label="目标库" required>
          <el-select v-model="form.tgtSchema" filterable placeholder="选择目标库" style="width: 360px" :disabled="!form.tgtDsId" @change="onTgtSchemaChange">
            <el-option v-for="s in tgtSchemas" :key="s" :label="s" :value="s" />
          </el-select>
        </el-form-item>
        <el-form-item label="同步模式" required>
          <el-select v-model="form.syncMode" style="width: 220px">
            <el-option label="全量" value="FULL" />
            <el-option label="仅增量" value="INCREMENTAL" />
            <el-option label="全量+增量" value="FULL_PLUS_INCR" />
          </el-select>
        </el-form-item>
        <el-form-item v-if="form.syncMode === 'INCREMENTAL'" label="起始 SCN">
          <el-input-number v-model="form.migrateConfig.incrStartScn" :controls="false" :min="0"
                           placeholder="留空则从断点/全量凭证起点续传" style="width: 260px" />
          <span class="tip-text" style="margin-left: 8px">仅增量：从指定 SCN 起拉取增量（留空自动续传）</span>
        </el-form-item>
        <el-form-item label="读取方式" required>
          <el-select v-model="form.readMode" style="width: 220px" :disabled="form.syncMode === 'FULL_PLUS_INCR'">
            <el-option label="一致性快照读（SCN / 一致性视图）" value="SNAPSHOT" />
            <el-option label="普通读" value="NORMAL" />
          </el-select>
          <span class="tip-text">全量+增量：快照读锁定（全量按 SCN 快照，增量从该 SCN 起持续同步）</span>
        </el-form-item>
        <el-form-item label="高级配置">
          <span style="margin-right: 16px">并发数
            <el-input-number v-model="form.migrateConfig.concurrency" :min="1" :max="16" size="mini" style="width: 90px" />
          </span>
          <span style="margin-right: 16px">表内分片
            <el-input-number v-model="form.migrateConfig.tableShards" :min="1" :max="32" size="mini" style="width: 90px" />
          </span>
          <span style="margin-right: 16px">批量行数
            <el-input-number v-model="form.migrateConfig.batchSize" :min="100" :max="50000" size="mini" style="width: 100px" />
          </span>
          <span v-if="form.syncMode !== 'INCREMENTAL'">迁移前 TRUNCATE 目标表
            <el-switch v-model="form.migrateConfig.truncate" />
          </span>
        </el-form-item>
        <el-form-item label="表映射" required>
          <el-button size="mini" type="primary" :loading="mappingLoading" :disabled="!form.srcDsId || !form.srcSchema" @click="loadSrcTables">
            从源端加载表（自动识别主键）
          </el-button>
          <span class="tip-text" style="margin-left: 8px">已选 {{ selectedCount }} 张</span>
          <el-button size="mini" type="text" :disabled="!tableMappings.length" @click="checkAll(true)">全选</el-button>
          <el-button size="mini" type="text" :disabled="!tableMappings.length" @click="checkAll(false)">清空</el-button>
          <el-input v-if="tableMappings.length" v-model="tableFilter" size="mini" clearable placeholder="输入表名过滤（只影响显示，不影响勾选）" style="width: 260px; margin-left: 8px" />
          <el-table ref="mappingTable" :data="filteredMappings" border size="mini" max-height="320" style="margin-top: 8px">
            <el-table-column label="选" width="40">
              <template slot-scope="{row}"><el-checkbox v-model="row.checked" /></template>
            </el-table-column>
            <el-table-column label="源表" prop="srcTable" min-width="160" show-overflow-tooltip />
            <el-table-column label="主键" prop="pkColumns" min-width="120" show-overflow-tooltip>
              <template slot-scope="{row}">{{ row.pkColumns || '（无）' }}</template>
            </el-table-column>
            <el-table-column label="目标表" min-width="180">
              <template slot-scope="{row}">
                <el-autocomplete v-model="row.tgtTable" size="mini" value-key="value" :fetch-suggestions="queryTgtTables"
                                 placeholder="同名自动匹配，可输入过滤" :disabled="tgtTableNames.length === 0" style="width: 100%" />
              </template>
            </el-table-column>
            <el-table-column label="分片" width="110">
              <template slot-scope="{row}">
                <el-input v-model="row.tableShards" size="mini" placeholder="全局" style="width: 80px"
                          @input="v => row.tableShards = (v || '').replace(/[^\d]/g, '')" />
              </template>
            </el-table-column>
            <el-table-column label="批次" width="110">
              <template slot-scope="{row}">
                <el-input v-model="row.batchSize" size="mini" placeholder="全局" style="width: 80px"
                          @input="v => row.batchSize = (v || '').replace(/[^\d]/g, '')" />
              </template>
            </el-table-column>
            <el-table-column label="字段映射" width="110">
              <template slot-scope="{row}">
                <el-button size="mini" type="text" :disabled="!row.tgtTable" @click="openColDialog(row)">
                  {{ row.columns && row.columns.length ? row.columns.length + ' 对' : '配置' }}
                </el-button>
              </template>
            </el-table-column>
          </el-table>
        </el-form-item>
      </el-form>
      <div slot="footer">
        <el-button @click="taskDialog = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="saveTask">保存</el-button>
      </div>
    </el-dialog>

    <!-- ================= 复制任务对话框（仅改任务名，其余配置沿用原任务） ================= -->
    <el-dialog title="复制任务" :visible.sync="copyDialog" width="480px">
      <el-form label-width="80px" size="small">
        <el-form-item label="任务名" required>
          <el-input v-model="copyForm.taskName" placeholder="任务名" maxlength="64" />
        </el-form-item>
      </el-form>
      <div slot="footer">
        <el-button @click="copyDialog = false">取消</el-button>
        <el-button type="primary" :loading="copySaving" @click="doCopy">复制</el-button>
      </div>
    </el-dialog>

    <!-- ================= 字段映射对话框（保存后才落库，未保存=维持原映射） ================= -->
    <el-dialog title="字段映射" :visible.sync="colDialog" width="760px" top="6vh" append-to-body>
      <template v-if="colRow">
        <div style="margin-bottom: 8px">
          <b>{{ colRow.srcTable }}</b>&nbsp;→&nbsp;<b>{{ colRow.tgtTable }}</b>
          <el-button size="mini" style="margin-left: 12px" :loading="colLoading" @click="autoMatchColumns">同名自动匹配</el-button>
          <el-button size="mini" :disabled="colLoading" @click="addColRow">添加一行</el-button>
          <span class="tip-text" style="margin-left: 8px">目标端无同名字段的行留空，可下拉补选；点「保存」映射才落库</span>
        </div>
        <el-table :data="colEdit.rows" border size="mini" max-height="420" v-loading="colLoading">
          <el-table-column label="源字段" min-width="240">
            <template slot-scope="{row}">
              <el-select v-model="row.srcColumn" size="mini" filterable placeholder="选择源字段">
                <el-option v-for="c in colSrcList" :key="c.name" :label="c.name + '（' + c.type + '）'" :value="c.name" />
              </el-select>
            </template>
          </el-table-column>
          <el-table-column label="目标字段" min-width="240">
            <template slot-scope="{row}">
              <el-select v-model="row.tgtColumn" size="mini" filterable placeholder="选择目标字段">
                <el-option v-for="c in colTgtList" :key="c.name" :label="c.name + '（' + c.type + '）'" :value="c.name" />
              </el-select>
            </template>
          </el-table-column>
          <el-table-column label="操作" width="70">
            <template slot-scope="{$index}">
              <el-button size="mini" type="text" @click="removeColRow($index)">删除</el-button>
            </template>
          </el-table-column>
        </el-table>
        <div class="tip-text" style="margin-top: 8px">
          未保存直接关闭=维持原映射；从未配置（0 对）的表按全列同名迁移；已保存的表仅迁移所列字段，源/目标按行顺序一一对应
        </div>
      </template>
      <div slot="footer">
        <el-button @click="colDialog = false">取消（不保存维持原映射）</el-button>
        <el-button type="primary" @click="saveColDialog">保存</el-button>
      </div>
    </el-dialog>

    <!-- ================= 表级进度对话框 ================= -->
    <el-dialog :title="'表级进度（run ' + (resultRun ? resultRun.id : '') + '）'" :visible.sync="resultDialog" width="900px" top="5vh">
      <template v-if="resultRun">
        <el-alert type="info" :closable="false" style="margin-bottom: 10px">
          <template v-if="resultRun.mode === 'incr'">
            状态：<b>{{ runStatusName(resultRun.status) }}</b>
            <span v-if="resultRun.errorMsg">；{{ resultRun.errorMsg }}</span>
          </template>
          <template v-else>
            状态：<b>{{ runStatusName(resultRun.status) }}</b>，
            表 {{ resultRun.doneTables || 0 }} / {{ resultRun.totalTables || 0 }}（成功 {{ resultRun.successTables || 0 }}<template v-if="resultRun.failedTables">，失败 {{ resultRun.failedTables }}</template>），
            已迁移 <b>{{ (resultRun.totalRows || 0).toLocaleString() }}</b> 行
            <span v-if="resultRun.errorMsg">；{{ resultRun.errorMsg }}</span>
          </template>
        </el-alert>
        <div style="margin-bottom: 8px; display: flex; align-items: center; justify-content: space-between">
          <el-radio-group v-model="resultQuery.status" size="mini" @change="onResultFilterChange">
            <el-radio-button label="">全部</el-radio-button>
            <el-radio-button label="RUNNING">进行中</el-radio-button>
            <el-radio-button label="FAILED">失败<template v-if="resultRun.failedTables">（{{ resultRun.failedTables }}）</template></el-radio-button>
            <el-radio-button label="SUCCESS">成功</el-radio-button>
          </el-radio-group>
          <el-button v-if="resultRun.mode !== 'incr' && resultRun.failedTables > 0 && resultRun.status !== 'RUNNING'" size="mini" type="warning" :loading="retrying" @click="retryFailedTables">重跑失败表（{{ resultRun.failedTables }}）</el-button>
        </div>
        <el-table v-loading="resultLoading" :data="resultTables" border size="mini" max-height="480">
          <el-table-column label="源表" prop="srcTable" min-width="150" show-overflow-tooltip />
          <el-table-column label="目标表" prop="tgtTable" min-width="150" show-overflow-tooltip />
          <el-table-column v-if="resultRun.mode !== 'incr'" label="主键" prop="pkColumns" min-width="100" show-overflow-tooltip>
            <template slot-scope="{row}">{{ row.pkColumns || '（无）' }}</template>
          </el-table-column>
          <el-table-column label="状态" width="80">
            <template slot-scope="{row}">
              <el-tag size="mini" :type="runStatusType(row.status)">{{ tableStatusName(row.status) }}</el-tag>
            </template>
          </el-table-column>
          <el-table-column v-if="resultRun.mode !== 'incr'" label="进度" min-width="200">
            <template slot-scope="{row}">
              <el-progress :percentage="pct(row)" :stroke-width="10" :status="row.status === 'SUCCESS' ? 'success' : (row.status === 'FAILED' ? 'exception' : undefined)" />
              <span class="tip-text">{{ (row.totalRows || 0).toLocaleString() }} / {{ (row.doneRows || 0).toLocaleString() }} 行</span>
            </template>
          </el-table-column>
          <el-table-column v-if="resultRun.mode !== 'incr'" label="耗时" width="90">
            <template slot-scope="{row}">{{ fmtMs(row.costMs) }}</template>
          </el-table-column>
          <el-table-column label="错误" min-width="140" show-overflow-tooltip>
            <template slot-scope="{row}">{{ row.errorMsg || '-' }}</template>
          </el-table-column>
          <el-table-column v-if="resultRun.mode !== 'incr'" label="操作" width="70" fixed="right">
            <template slot-scope="{row}">
              <el-button size="mini" type="text" :disabled="retrying || resultRun.status === 'RUNNING'" @click="retryTable(row)">重跑</el-button>
            </template>
          </el-table-column>
        </el-table>
        <el-pagination
          :current-page.sync="resultQuery.pageNum"
          :page-size.sync="resultQuery.pageSize"
          :page-sizes="[50, 100, 200]"
          :total="resultTotal"
          layout="total, sizes, prev, pager, next"
          style="margin-top: 8px; text-align: right"
          @size-change="onResultPageSizeChange"
          @current-change="loadResultTables" />
      </template>
    </el-dialog>
  </div>
</template>

<script>
import * as migrateApi from '@/api/migrate'
import { list as jdbcDsList } from '@/api/feige-jdbcDatasource'

export default {
  name: 'DataMigrate',
  data() {
    return {
      activeTab: 'task',
      dsList: [],
      taskLoading: false,
      taskList: [],
      taskTotal: 0,
      taskQuery: { pageNum: 1, pageSize: 10, searchName: '' },
      runLoading: false,
      runList: [],
      runTotal: 0,
      runQuery: { taskId: null, pageNum: 1, pageSize: 10 },
      runPollTimer: null,
      // 任务对话框
      taskDialog: false,
      isEdit: false,
      saving: false,
      // 复制任务弹窗
      copyDialog: false,
      copySaving: false,
      copyForm: { id: null, taskName: '' },
      srcSchemas: [],
      tgtSchemas: [],
      tgtTableNames: [],
      // 字段映射弹窗
      colDialog: false,
      colRow: null,
      colEdit: { rows: [] },
      colSrcList: [],
      colTgtList: [],
      colLoading: false,
      tableMappings: [],
      tableFilter: '',
      mappingLoading: false,
      form: this.emptyForm(),
      // 表级进度对话框
      resultDialog: false,
      resultRun: null,
      resultTables: [],
      resultTotal: 0,
      resultQuery: { pageNum: 1, pageSize: 50, status: '' },
      resultLoading: false,
      resultPollTimer: null,
      // 重跑请求中（防重复提交）
      retrying: false
    }
  },
  watch: {
    // 全量+增量：锁定一致性快照读（全量按 SCN 快照，增量从该 SCN 起持续同步）
    'form.syncMode'(v) {
      if (v === 'FULL_PLUS_INCR') {
        this.form.readMode = 'SNAPSHOT'
      }
    }
  },
  computed: {
    // 表名过滤（只影响显示，勾选状态挂在行数据上不受影响）
    filteredMappings() {
      const q = (this.tableFilter || '').trim().toLowerCase()
      if (!q) return this.tableMappings
      return this.tableMappings.filter(m => (m.srcTable || '').toLowerCase().indexOf(q) >= 0)
    },
    // 勾选的表（保存用）
    checkedMappings() {
      return this.tableMappings.filter(m => m.checked)
    },
    selectedCount() {
      return this.checkedMappings.length
    }
  },
  created() {
    this.loadTasks()
    this.loadDs()
  },
  beforeDestroy() {
    this.stopRunPoll()
    this.stopResultPoll()
  },
  methods: {
    emptyForm() {
      return {
        id: null,
        taskName: '',
        srcDsId: null,
        srcSchema: '',
        tgtDsId: null,
        tgtSchema: '',
        syncMode: 'FULL',
        readMode: 'SNAPSHOT',
        migrateConfig: { concurrency: 6, tableShards: 4, batchSize: 1000, truncate: false, incrStartScn: null }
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
      migrateApi.taskPage(this.taskQuery).then(response => {
        const data = response || {}
        this.taskList = data.records || []
        this.taskTotal = data.total || 0
        this.scheduleRunPoll()
      }).finally(() => { this.taskLoading = false })
    },
    loadRuns() {
      this.runLoading = true
      migrateApi.runPage(this.runQuery).then(response => {
        const data = response || {}
        this.runList = data.records || []
        this.runTotal = data.total || 0
        this.scheduleRunPoll()
      }).finally(() => { this.runLoading = false })
    },
    searchTasks() {
      this.taskQuery.pageNum = 1
      this.loadTasks()
    },
    onTabChange() {
      if (this.activeTab === 'run') {
        this.loadRuns()
        if (this.taskList.length === 0) this.loadTasks()
      } else {
        this.stopRunPoll()
      }
    },
    // ============ schema 联动 ============
    onSrcDsChange() {
      this.form.srcSchema = ''
      this.srcSchemas = []
      this.tableMappings = []
      this.tableFilter = ''
      if (this.form.srcDsId) this.loadSchemas(this.form.srcDsId, true)
    },
    onSrcSchemaChange() {
      this.tableMappings = []
      this.tableFilter = ''
    },
    onTgtDsChange() {
      this.form.tgtSchema = ''
      this.tgtSchemas = []
      if (this.form.tgtDsId) this.loadSchemas(this.form.tgtDsId, false)
    },
    loadSchemas(dsId, isSrc) {
      migrateApi.getSchemas({ datasourceId: dsId }).then(res => {
        if (isSrc) this.srcSchemas = res || []
        else this.tgtSchemas = res || []
      })
    },
    loadSrcTables() {
      this.mappingLoading = true
      migrateApi.getTables({ datasourceId: this.form.srcDsId, schema: this.form.srcSchema }).then(res => {
        this.tableMappings = (res || []).map(t => ({
          srcTable: t.srcTable,
          tgtTable: this.autoMatchTgtTable(t.srcTable),
          pkColumns: t.pkColumns,
          tableShards: null,
          batchSize: null,
          columns: null,
          checked: true
        }))
        this.tableFilter = ''
        this.$message.success('已加载 ' + this.tableMappings.length + ' 张源表' +
          (this.tgtTableNames.length ? '，目标表已同名自动匹配' : ''))
      }).finally(() => { this.mappingLoading = false })
    },
    // 表清单全选/清空勾选
    checkAll(checked) {
      this.tableMappings.forEach(m => { this.$set(m, 'checked', checked) })
    },
    // 目标表自动补全建议（按输入过滤，最多 20 条，避免大库全量渲染选项）
    queryTgtTables(queryString, cb) {
      const q = (queryString || '').trim().toLowerCase()
      const hits = this.tgtTableNames
        .filter(t => !q || t.toLowerCase().indexOf(q) >= 0)
        .slice(0, 20)
        .map(t => ({ value: t }))
      cb(hits)
    },
    onTgtSchemaChange() {
      this.tgtTableNames = []
      this.tableMappings.forEach(m => { m.tgtTable = '' })
      this.loadTgtTables()
    },
    loadTgtTables() {
      if (!this.form.tgtDsId || !this.form.tgtSchema) return
      migrateApi.getTables({ datasourceId: this.form.tgtDsId, schema: this.form.tgtSchema }).then(res => {
        this.tgtTableNames = (res || []).map(t => t.srcTable)
        // 已加载源表的补同名匹配（不覆盖用户已手选的目标表）
        this.tableMappings.forEach(m => {
          if (!m.tgtTable) m.tgtTable = this.autoMatchTgtTable(m.srcTable)
        })
      })
    },
    autoMatchTgtTable(src) {
      const hit = this.tgtTableNames.find(t => t.toLowerCase() === (src || '').toLowerCase())
      return hit || ''
    },
    // ============ 字段映射（编辑副本，点保存才写回） ============
    openColDialog(row) {
      this.colRow = row
      this.colEdit = { rows: (row.columns || []).map(c => ({ srcColumn: c.srcColumn, tgtColumn: c.tgtColumn })) }
      this.colDialog = true
      this.colLoading = true
      this.colSrcList = []
      this.colTgtList = []
      const pSrc = migrateApi.getColumns({ datasourceId: this.form.srcDsId, schema: this.form.srcSchema, table: row.srcTable })
      const pTgt = migrateApi.getColumns({ datasourceId: this.form.tgtDsId, schema: this.form.tgtSchema, table: row.tgtTable })
      Promise.all([pSrc, pTgt]).then(([src, tgt]) => {
        this.colSrcList = src || []
        this.colTgtList = tgt || []
        // 首次打开（未配置过）自动同名匹配（仅填副本预览，保存才落库）
        if (!this.colEdit.rows.length) {
          this.autoMatchColumns()
        }
      }).finally(() => { this.colLoading = false })
    },
    autoMatchColumns() {
      const cols = []
      this.colSrcList.forEach(s => {
        const hit = this.colTgtList.find(t => t.name.toLowerCase() === s.name.toLowerCase())
        cols.push({ srcColumn: s.name, tgtColumn: hit ? hit.name : '' })
      })
      this.colEdit.rows = cols
    },
    addColRow() {
      this.colEdit.rows.push({ srcColumn: '', tgtColumn: '' })
    },
    removeColRow(idx) {
      this.colEdit.rows.splice(idx, 1)
    },
    /** 保存字段映射（清空所有行=恢复全列同名迁移） */
    saveColDialog() {
      const rows = this.colEdit.rows
        .filter(r => r.srcColumn && r.srcColumn.trim())
        .map(r => ({ srcColumn: r.srcColumn.trim(), tgtColumn: (r.tgtColumn || '').trim() }))
      this.$set(this.colRow, 'columns', rows.length ? rows : null)
      this.colDialog = false
    },
    // ============ 任务编辑 ============
    openCopy(row) {
      this.copyForm = { id: row.id, taskName: (row.taskName || '') + '_副本' }
      this.copyDialog = true
    },
    doCopy() {
      const name = (this.copyForm.taskName || '').trim()
      if (!name) {
        this.$message.warning('请输入任务名')
        return
      }
      this.copySaving = true
      migrateApi.copyTask(this.copyForm.id, name).then(() => {
        this.$message.success('复制成功')
        this.copyDialog = false
        this.loadTasks()
      }).finally(() => { this.copySaving = false })
    },
    openCreate() {
      this.isEdit = false
      this.form = this.emptyForm()
      this.srcSchemas = []
      this.tgtSchemas = []
      this.tgtTableNames = []
      this.tableMappings = []
      this.tableFilter = ''
      this.taskDialog = true
    },
    openEdit(row) {
      migrateApi.taskDetail(row.id).then(task => {
        this.isEdit = true
        this.form = {
          id: task.id,
          taskName: task.taskName,
          srcDsId: task.srcDsId,
          srcSchema: task.srcSchema,
          tgtDsId: task.tgtDsId,
          tgtSchema: task.tgtSchema,
          syncMode: task.syncMode,
          readMode: task.readMode,
          migrateConfig: Object.assign({ concurrency: 6, tableShards: 4, batchSize: 1000, truncate: false, incrStartScn: null },
            JSON.parse(task.migrateConfig || '{}'))
        }
        this.tableMappings = JSON.parse(task.tableMapping || '[]').map(m => Object.assign({ checked: true }, m))
        if (task.srcDsId) this.loadSchemas(task.srcDsId, true)
        if (task.tgtDsId) this.loadSchemas(task.tgtDsId, false)
        if (task.tgtDsId && task.tgtSchema) this.loadTgtTables()
        this.taskDialog = true
      })
    },
    saveTask() {
      if (!this.form.taskName || !this.form.srcDsId || !this.form.tgtDsId ||
        !this.form.srcSchema || !this.form.tgtSchema) {
        this.$message.warning('请完整填写任务配置')
        return
      }
      if (this.checkedMappings.length === 0) {
        this.$message.warning('请至少勾选一张源表')
        return
      }
      if (this.checkedMappings.some(m => !m.tgtTable)) {
        this.$message.warning('存在未选择目标表的源表，请先补全目标表')
        return
      }
      if ((this.form.syncMode === 'FULL_PLUS_INCR' || this.form.syncMode === 'INCREMENTAL') &&
        this.dsTypeOf(this.form.srcDsId) !== 'oracle') {
        this.$message.warning('增量（LogMiner）仅支持 Oracle → MySQL 方向')
        return
      }
      const payload = Object.assign({}, this.form, {
        tableMappings: this.checkedMappings.map(m => {
          const columns = (m.columns || []).filter(c => c.srcColumn && c.tgtColumn)
          return {
            srcTable: m.srcTable, tgtTable: m.tgtTable, pkColumns: m.pkColumns,
            tableShards: this.normalizeTableLevelInt(m.tableShards, 1, 32, m.srcTable, '分片'),
            batchSize: this.normalizeTableLevelInt(m.batchSize, 100, 50000, m.srcTable, '批次'),
            columns: columns.length ? columns : null
          }
        })
      })
      this.saving = true
      const req = this.isEdit ? migrateApi.updateTask(payload) : migrateApi.createTask(payload)
      req.then(() => {
        this.$message.success(this.isEdit ? '更新成功' : '创建成功')
        this.taskDialog = false
        this.loadTasks()
      }).finally(() => { this.saving = false })
    },
    normalizeTableLevelInt(v, min, max, srcTable, label) {
      const s = v == null ? '' : String(v).trim()
      if (s === '') return null
      if (!/^\d+$/.test(s)) {
        this.$message.warning('表 ' + srcTable + ' 的「' + label + '」不是有效整数，已按全局配置处理')
        return null
      }
      const n = parseInt(s, 10)
      if (n < min || n > max) {
        this.$message.warning('表 ' + srcTable + ' 的「' + label + '」需在 ' + min + '~' + max + ' 之间，已按全局配置处理')
        return null
      }
      return n
    },
    delTask(row) {
      this.$confirm(`删除任务「${row.taskName}」？执行历史与表级结果将一并删除`, '提示', { type: 'warning' })
        .then(() => {
          migrateApi.deleteTask(row.id).then(() => {
            this.$message.success('删除成功')
            this.loadTasks()
          })
        }).catch(() => {})
    },
    // ============ 执行 ============
    checkedTargets(counts, tables) {
      if (!Array.isArray(counts) || !counts.length || counts.some(c => !c ||
        typeof c.srcTable !== 'string' || !c.srcTable.trim() || typeof c.table !== 'string' || !c.table.trim() ||
        !Number.isSafeInteger(c.rows) || c.rows < 0)) {
        throw new Error('目标表预检结果无效，已阻止启动')
      }
      if (tables) {
        const returned = new Set(counts.map(c => c.srcTable.trim().toUpperCase()))
        if (returned.size !== tables.length || tables.some(t => !returned.has(t.trim().toUpperCase()))) {
          throw new Error('预检结果与所选源表不一致，已阻止重跑')
        }
      }
      return counts.filter(c => c.rows > 0)
    },
    startRun(row) {
      const fullIncr = row.syncMode === 'FULL_PLUS_INCR'
      const incrOnly = row.syncMode === 'INCREMENTAL'
      const tip = fullIncr
        ? `启动「全量+增量」任务「${row.taskName}」？每次启动都会先执行全量，成功后再自动启动增量同步。`
        : incrOnly
          ? `启动增量任务「${row.taskName}」？${row.lastScn ? '从断点 SCN ' + row.lastScn + ' 续传' : '无断点时从任务配置/全量凭证起点开始'}`
          : `执行全量迁移任务「${row.taskName}」？迁移前会按任务配置决定是否 TRUNCATE 目标表`
      const doLaunch = (allowNonEmptyTargets) => {
        migrateApi.startRun(row.id, { allowNonEmptyTargets: !!allowNonEmptyTargets }).then(() => {
          this.$message.success('已启动')
          this.activeTab = 'run'
          this.runQuery.taskId = row.id
          this.runQuery.pageNum = 1
          this.loadRuns()
        })
      }
      // 仅增量不清表，无需检查目标表数据量
      if (incrOnly) {
        this.$confirm(tip, '提示', { type: 'warning' }).then(() => doLaunch(false)).catch(() => {})
        return
      }
      // 全量 / 全量+增量：启动前检查目标表是否已有数据，检查失败不得继续启动。
      migrateApi.targetRowCounts(row.id).then(counts => {
        const nonEmpty = this.checkedTargets(counts)
        if (nonEmpty.length) {
          const list = nonEmpty.map(c => c.table).join('、')
          this.$confirm(`以下目标表已有数据：${list}，确认覆盖这些已有数据并继续全量同步？`, '目标表已有数据', { type: 'warning' })
            .then(() => doLaunch(true)).catch(() => {})
        } else {
          this.$confirm(tip, '提示', { type: 'warning' }).then(() => doLaunch(false)).catch(() => {})
        }
      }).catch(err => {
        this.$message.error((err && err.message) || '目标表预检失败，已阻止启动')
      })
    },
    cancelRun(row) {
      const paused = row.mode === 'incr'
      const tip = paused
        ? '暂停该增量执行？水位已实时保存，再次启动将从断点 SCN 续传'
        : '取消该次迁移？已完成表的数据保留'
      const okMsg = paused ? '已发起暂停' : '已发起取消'
      this.$confirm(tip, '提示', { type: 'warning' }).then(() => {
        migrateApi.cancelRun(row.id).then(() => {
          this.$message.success(okMsg)
          this.loadRuns()
        })
      }).catch(() => {})
    },
    resumeRun(row) {
      this.$confirm('启动该增量执行？将从断点 SCN 继续尾随（在原执行记录上恢复，不重新全量）', '提示', { type: 'warning' })
        .then(() => {
          migrateApi.resumeIncr(row.taskId).then(() => {
            this.$message.success('已启动')
            this.loadRuns()
          })
        }).catch(() => {})
    },
    terminateRun(row) {
      this.$confirm('终止该增量执行？终止后任务不允许再启动（已应用的 SCN 保留展示）', '终止确认', { type: 'warning' })
        .then(() => {
          migrateApi.terminateRun(row.id).then(() => {
            this.$message.success('已终止')
            this.loadRuns()
            this.loadTasks()
          })
        }).catch(() => {})
    },
    viewTaskRuns(row) {
      this.activeTab = 'run'
      this.runQuery.taskId = row.id
      this.runQuery.pageNum = 1
      this.loadRuns()
    },
    // ============ 表级进度 ============
    viewProgress(row) {
      this.resultRun = Object.assign({}, row)
      this.resultDialog = true
      this.resultQuery.pageNum = 1
      this.loadResultTables()
      this.scheduleResultPoll()
    },
    // ============ 重跑 ============
    retryTable(row) {
      this.doRetry([row.srcTable])
    },
    retryFailedTables() {
      // 分页/筛选后当前页不一定包含全部失败表，单独拉全量失败表清单
      this.resultLoading = true
      migrateApi.tableResults({ runId: this.resultRun.id, pageNum: 1, pageSize: 100000, status: 'FAILED' }).then(res => {
        const names = ((res && res.records) || []).map(t => t.srcTable)
        if (!names.length) {
          this.$message.warning('没有失败表')
          return
        }
        this.doRetry(names)
      }).finally(() => { this.resultLoading = false })
    },
    doRetry(tables) {
      if (this.retrying) return
      const taskId = this.resultRun && this.resultRun.taskId
      if (!taskId) {
        this.$message.error('缺少任务信息，无法重跑')
        return
      }
      const tip = tables.length === 1
        ? '重跑表「' + tables[0] + '」？将生成新的执行记录，只迁移这 1 张表；truncate 按任务配置执行且只作用于该表。'
        : '重跑选中的 ' + tables.length + ' 张表？将生成新的执行记录，只迁移这些表；truncate 按任务配置执行且只作用于这些表。'
      this.$confirm(tip, '重跑确认', { type: 'warning' }).then(() => {
        this.retrying = true
        migrateApi.targetRowCounts(taskId, tables).then(counts => {
          const nonEmpty = this.checkedTargets(counts, tables)
          if (nonEmpty.length) {
            const list = nonEmpty.map(c => c.table).join('、')
            return this.$confirm(`以下重跑目标表已有数据：${list}，确认覆盖并继续？`, '目标表已有数据', { type: 'warning' })
              .then(() => migrateApi.retryRun(taskId, tables, { allowNonEmptyTargets: true }))
          }
          return migrateApi.retryRun(taskId, tables, { allowNonEmptyTargets: false })
        }).then(runId => {
          this.$message.success('已启动重跑，新执行记录 run ' + runId)
          this.resultDialog = false
          // 切到运行历史并直接打开新 run 明细
          this.runQuery.taskId = taskId
          this.runQuery.pageNum = 1
          this.loadRuns()
          this.activeTab = 'run'
          migrateApi.runProgress(runId).then(run => {
            this.viewProgress(run || { id: runId, taskId: taskId, status: 'RUNNING' })
          }).catch(() => {
            this.viewProgress({ id: runId, taskId: taskId, status: 'RUNNING' })
          })
        }).catch(() => {}).finally(() => { this.retrying = false })
      }).catch(() => {})
    },
    loadResultTables() {
      this.resultLoading = true
      migrateApi.tableResults({
        runId: this.resultRun.id,
        pageNum: this.resultQuery.pageNum,
        pageSize: this.resultQuery.pageSize,
        status: this.resultQuery.status || undefined
      }).then(res => {
        this.resultTables = (res && res.records) || []
        this.resultTotal = (res && res.total) || 0
      }).finally(() => { this.resultLoading = false })
    },
    // 切换状态筛选：回到第 1 页
    onResultFilterChange() {
      this.resultQuery.pageNum = 1
      this.loadResultTables()
    },
    // 切换每页条数：回到第 1 页
    onResultPageSizeChange() {
      this.resultQuery.pageNum = 1
      this.loadResultTables()
    },
    scheduleResultPoll() {
      this.stopResultPoll()
      if (this.resultRun && this.resultRun.status === 'RUNNING') {
        this.resultPollTimer = setInterval(() => {
          migrateApi.runProgress(this.resultRun.id).then(run => {
            this.resultRun = run
            this.loadResultTables()
            if (run.status !== 'RUNNING') this.stopResultPoll()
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
    scheduleRunPoll() {
      this.stopRunPoll()
      const hasRunning = this.activeTab === 'run' && this.runList.some(r => r.status === 'RUNNING')
      if (hasRunning) {
        this.runPollTimer = setInterval(() => this.loadRuns(), 5000)
      }
    },
    stopRunPoll() {
      if (this.runPollTimer) {
        clearInterval(this.runPollTimer)
        this.runPollTimer = null
      }
    },
    // ============ 展示辅助 ============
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
      return t ? t.taskName : ('#' + id)
    },
    mappingCount(row) {
      try { return (JSON.parse(row.tableMapping || '[]') || []).length } catch (e) { return 0 }
    },
    runBinlogOf(row) {
      const t = this.taskList.find(t => t.id === row.taskId)
      return t && t.lastBinlogFile ? t.lastBinlogFile + ':' + t.lastBinlogPos : ''
    },
    pct(row) {
      if (row.status === 'SUCCESS') return 100
      const total = row.totalRows || 0
      if (!total) return 0
      return Math.min(99, Math.round((row.doneRows || 0) * 100 / total))
    },
    runStatusType(s) {
      return { RUNNING: 'primary', SUCCESS: 'success', FAILED: 'danger', CANCELED: 'info', PAUSED: 'warning', STOPPED: 'info' }[s] || 'info'
    },
    runStatusName(s) {
      return { RUNNING: '执行中', SUCCESS: '成功', FAILED: '失败', CANCELED: '已取消', PAUSED: '已暂停', STOPPED: '已终止' }[s] || s
    },
    tableStatusName(s) {
      return { PENDING: '等待', RUNNING: '迁移中', SUCCESS: '成功', FAILED: '失败', CANCELED: '已取消', PAUSED: '已暂停' }[s] || s
    },
    fmtTime(t) {
      return t ? new Date(t).toLocaleString('zh-CN', { hour12: false }) : '-'
    },
    fmtDuration(a, b) {
      if (!a) return '-'
      return this.fmtMs((b ? new Date(b) : new Date()) - new Date(a))
    },
    fmtMs(ms) {
      if (ms == null) return '-'
      if (ms < 1000) return ms + 'ms'
      const s = Math.floor(ms / 1000)
      if (s < 60) return s + 's'
      return Math.floor(s / 60) + 'm' + (s % 60) + 's'
    }
  }
}
</script>

<style scoped>
.filter-container { margin-bottom: 12px; }
.tip-text { color: #909399; font-size: 12px; }
.danger-text { color: #f56c6c; }
</style>
