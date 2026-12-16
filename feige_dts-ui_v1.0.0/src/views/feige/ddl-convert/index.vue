<template>
  <div class="app-container">
    <el-steps :active="active" finish-status="success" align-center style="margin-bottom: 20px">
      <el-step title="选择"></el-step>
      <el-step title="预检"></el-step>
      <el-step title="预览"></el-step>
      <el-step title="执行"></el-step>
    </el-steps>

    <!-- ============ Step 1 选择 ============ -->
    <div v-show="active === 0">
      <el-row :gutter="12">
        <el-col :span="12">
          <el-card shadow="never">
            <div slot="header"><span>源端（Oracle）</span></div>
            <el-form label-width="90px" size="small">
              <el-form-item label="数据源">
                <el-select
                  v-model="form.srcDsId"
                  filterable
                  style="width: 100%"
                  placeholder="选择 Oracle 数据源"
                  @change="onSrcDsChange"
                >
                  <el-option v-for="d in srcDsList" :key="d.id" :label="d.datasourceName" :value="d.id" />
                </el-select>
              </el-form-item>
              <el-form-item label="Schema">
                <el-select
                  v-model="form.srcSchema"
                  filterable
                  style="width: 100%"
                  placeholder="选择 Schema"
                  @change="onSchemaChange"
                >
                  <el-option v-for="s in schemaList" :key="s" :label="s" :value="s" />
                </el-select>
              </el-form-item>
              <el-form-item label="范围">
                <el-radio-group v-model="tableMode">
                  <el-radio-button label="all">整个 Schema</el-radio-button>
                  <el-radio-button label="custom">指定表</el-radio-button>
                </el-radio-group>
              </el-form-item>
              <el-form-item v-if="tableMode === 'all'" label="表名前缀">
                <el-input v-model="options.tablePrefix" placeholder="多个用逗号分隔，留空表示全部" />
              </el-form-item>
              <el-form-item v-if="tableMode === 'all'" label="排除表">
                <el-input v-model="options.excludeTables" placeholder="多个用逗号分隔" />
              </el-form-item>
              <el-form-item v-else label="选择表">
                <el-popover v-model="tablePanelVisible" placement="bottom-start" width="420" trigger="click">
                  <div slot="reference" class="table-pick-trigger">
                    <template v-if="selectedTables.length">
                      <el-tag
                        v-for="t in selectedTables.slice(0, 5)"
                        :key="t"
                        size="mini"
                        closable
                        @close="onTagClose($event, t)"
                      >{{ t }}</el-tag>
                      <el-tag v-if="selectedTables.length > 5" size="mini" type="info">+{{ selectedTables.length - 5 }}</el-tag>
                    </template>
                    <span v-else class="table-pick-placeholder">点击选择表（可搜索、多选）</span>
                    <i class="el-icon-arrow-down table-pick-arrow" :class="{ 'is-reverse': tablePanelVisible }" />
                  </div>
                  <div class="table-pick-panel">
                    <div class="table-pick-toolbar">
                      <el-input
                        v-model="tableSearch"
                        size="mini"
                        prefix-icon="el-icon-search"
                        placeholder="搜索表名"
                        clearable
                        style="flex: 1"
                      />
                      <el-button size="mini" @click="pickSelectAllFiltered">全选</el-button>
                      <el-button size="mini" @click="pickClearFiltered">清空</el-button>
                    </div>
                    <div class="table-pick-list">
                      <el-checkbox-group v-model="selectedTables">
                        <div v-for="t in filteredTables" :key="t" class="table-pick-item">
                          <el-checkbox :label="t">{{ t }}</el-checkbox>
                        </div>
                      </el-checkbox-group>
                      <div v-if="filteredTables.length === 0" class="table-pick-empty">
                        {{ tableList.length === 0 ? '暂无表，请先选择数据源和 Schema' : '无匹配表' }}
                      </div>
                    </div>
                    <div class="table-pick-footer">已选 {{ selectedTables.length }} / {{ tableList.length }} 张</div>
                  </div>
                </el-popover>
              </el-form-item>
            </el-form>
          </el-card>
        </el-col>

        <el-col :span="12">
          <el-card shadow="never">
            <div slot="header"><span>目标端（MySQL）</span></div>
            <el-form label-width="90px" size="small">
              <el-form-item label="数据源">
                <el-select
                  v-model="form.tgtDsId"
                  filterable
                  style="width: 100%"
                  placeholder="选择 MySQL 数据源"
                  @change="onTgtDsChange"
                >
                  <el-option v-for="d in tgtDsList" :key="d.id" :label="d.datasourceName" :value="d.id" />
                </el-select>
              </el-form-item>
              <el-form-item label="目标库">
                <el-select v-model="form.tgtDatabase" filterable style="width: 100%" placeholder="选择库">
                  <el-option v-for="d in dbList" :key="d" :label="d" :value="d" />
                </el-select>
              </el-form-item>
            </el-form>

            <el-divider content-position="left">转换选项</el-divider>
            <el-form label-width="110px" size="small">
              <el-form-item label="冲突策略">
                <el-select v-model="options.conflictStrategy" style="width: 100%">
                  <el-option label="跳过已存在（IF NOT EXISTS）" value="IF_NOT_EXISTS" />
                  <el-option label="先删再建（DROP_CREATE）" value="DROP_CREATE" />
                </el-select>
              </el-form-item>
              <el-form-item label="字符集/排序">
                <el-col :span="12">
                  <el-select v-model="options.charset" style="width: 95%">
                    <el-option label="utf8mb4" value="utf8mb4" />
                    <el-option label="utf8" value="utf8" />
                    <el-option label="gbk" value="gbk" />
                  </el-select>
                </el-col>
                <el-col :span="12">
                  <el-select v-model="options.collate" style="width: 100%">
                    <el-option label="utf8mb4_general_ci" value="utf8mb4_general_ci" />
                    <el-option label="utf8mb4_bin" value="utf8mb4_bin" />
                    <el-option label="utf8_general_ci" value="utf8_general_ci" />
                    <el-option label="gbk_chinese_ci" value="gbk_chinese_ci" />
                  </el-select>
                </el-col>
              </el-form-item>
              <el-form-item label="存储引擎">
                <el-select v-model="options.engine" style="width: 100%">
                  <el-option label="InnoDB" value="InnoDB" />
                  <el-option label="MyISAM" value="MyISAM" />
                </el-select>
              </el-form-item>
              <el-form-item label="大小写">
                <el-checkbox v-model="options.lowerCaseTableName">表名转小写</el-checkbox>
                <el-checkbox v-model="options.lowerCaseColumnName">字段名转小写</el-checkbox>
              </el-form-item>
              <el-form-item label="主键">
                <div style="color: #909399; font-size: 12px; line-height: 16px">
                  无主键的表可在预览页勾选"自动自增主键"建表，或用不含主键的正常版建表，两种 DDL 均可在界面修改
                </div>
              </el-form-item>
              <el-form-item label="AI 转换">
                <div>
                  <el-checkbox v-model="options.aiEnabled">启用大模型</el-checkbox>
                  <el-checkbox v-model="options.aiForAll">全部表交给大模型转换</el-checkbox>
                </div>
                <el-row v-if="options.aiEnabled" :gutter="8" style="margin-top: 6px">
                  <el-col :span="12">
                    <div style="color: #909399; font-size: 12px; margin-bottom: 2px">每次请求表数（1~20）</div>
                    <el-input-number
                      v-model="options.aiBatchSize"
                      :min="1"
                      :max="20"
                      :step="1"
                      step-strictly
                      size="small"
                      controls-position="right"
                      style="width: 100%"
                    />
                  </el-col>
                  <el-col :span="12">
                    <div style="color: #909399; font-size: 12px; margin-bottom: 2px">AI 并行度（1~64）</div>
                    <el-input-number
                      v-model="options.aiConcurrency"
                      :min="1"
                      :max="64"
                      :step="1"
                      step-strictly
                      size="small"
                      controls-position="right"
                      style="width: 100%"
                    />
                  </el-col>
                </el-row>
                <el-input
                  v-model="options.aiPrompt"
                  type="textarea"
                  :rows="3"
                  maxlength="500"
                  show-word-limit
                  style="margin-top: 6px"
                  placeholder="可选，自定义 AI 提示词，将追加在内置提示词后；留空使用内置提示词"
                />
              </el-form-item>
            </el-form>
          </el-card>
        </el-col>
      </el-row>
    </div>

    <!-- ============ Step 2 预检 ============ -->
    <div v-show="active === 1">
      <el-alert
        v-for="(g, i) in globalIssues"
        :key="'g' + i"
        :title="g"
        type="error"
        show-icon
        :closable="false"
        style="margin-bottom: 10px"
      />
      <div v-if="precheckResult" style="margin-bottom: 10px">
        <el-tag>共 {{ precheckResult.total }} 张</el-tag>
        <el-tag type="success">通过 {{ precheckResult.passCount }}</el-tag>
        <el-tag type="warning">告警 {{ precheckResult.warnCount }}</el-tag>
        <el-tag type="danger">阻断 {{ precheckResult.blockCount }}</el-tag>
        <el-button size="mini" style="margin-left: 10px" @click="runPrecheck">重新预检</el-button>
      </div>
      <el-table
        v-loading="precheckLoading"
        :data="precheckItems"
        border
        height="480"
        size="small"
      >
        <el-table-column prop="tableName" label="表名" min-width="160" show-overflow-tooltip />
        <el-table-column label="状态" width="90" align="center">
          <template slot-scope="{ row }">
            <el-tag size="mini" :type="levelType(row.level)">{{ row.level }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="主键" width="180">
          <template slot-scope="{ row }">
            <el-tag v-if="row.hasPrimaryKey" size="mini" type="success">{{ row.primaryKeys.join(',') }}</el-tag>
            <el-tag v-else size="mini" type="danger">无主键</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="问题">
          <template slot-scope="{ row }">
            <div v-for="(isu, idx) in row.issues" :key="idx" style="line-height: 20px">
              <el-tag size="mini" :type="isu.level === 'BLOCK' ? 'danger' : 'warning'">{{ isu.code }}</el-tag>
              <span style="margin-left: 4px">{{ isu.message }}</span>
            </div>
            <span v-if="!row.issues.length">-</span>
          </template>
        </el-table-column>
      </el-table>
    </div>

    <!-- ============ Step 3 预览 ============ -->
    <div v-show="active === 2">
      <div style="margin-bottom: 10px">
        <el-tag>共 {{ previewTotal }} 张表</el-tag>
        <el-tag v-if="previewResult && previewResult.aiConverted > 0" type="success">
          AI 转换 {{ previewResult.aiConverted }} 张
        </el-tag>
        <el-button size="mini" style="margin-left: 10px" @click="copyCurrentDdl">复制当前 DDL</el-button>
        <el-button size="mini" @click="copyCurrentDrop">复制当前 DROP</el-button>
        <el-button
          size="mini"
          :disabled="!previewResult || !previewResult.taskId"
          @click="downloadSqlFile('normal')"
        >下载 SQL（有主键表）</el-button>
        <el-button
          size="mini"
          type="warning"
          :disabled="!previewResult || !previewResult.taskId || !(previewResult.noPkTableCount > 0)"
          @click="downloadSqlFile('autopk')"
        >下载 SQL（无主键表·自增主键）</el-button>
      </div>
      <el-row :gutter="12">
        <el-col :span="9">
          <el-table
            v-loading="previewLoading"
            :data="previewItems"
            border
            height="520"
            size="small"
            highlight-current-row
            @current-change="onSelectTable"
          >
            <el-table-column prop="tableName" label="表名" show-overflow-tooltip />
            <el-table-column label="主键" width="130">
              <template slot-scope="{ row }">
                <el-tag v-if="row.hasPrimaryKey" size="mini" type="success">{{ row.primaryKeys.join(',') }}</el-tag>
                <template v-else>
                  <el-tag size="mini" type="danger">无主键</el-tag>
                  <el-tag v-if="row.autoPkColumn" size="mini" type="primary" style="margin-left: 4px">
                    自增 {{ row.autoPkColumn }}
                  </el-tag>
                </template>
              </template>
            </el-table-column>
            <el-table-column label="状态" width="80" align="center">
              <template slot-scope="{ row }">
                <el-tag size="mini" :type="levelType(row.status)">{{ row.status }}</el-tag>
              </template>
            </el-table-column>
            <el-table-column label="AI" width="50" align="center">
              <template slot-scope="{ row }">
                <span v-if="row.aiUsed" style="color: #409EFF">AI</span>
              </template>
            </el-table-column>
          </el-table>
          <el-pagination
            small
            layout="prev, pager, next"
            :total="previewTotal"
            :page-size="pageSize"
            :current-page.sync="previewPageNum"
            @current-change="loadPreviewPage"
          />
        </el-col>
        <el-col :span="15">
          <el-card v-if="currentTable" shadow="never">
            <div slot="header">
              <span>{{ currentTable.tableName }}</span>
              <el-tag v-if="currentTable.hasPrimaryKey" size="mini" type="success" style="margin-left: 8px">
                主键 {{ currentTable.primaryKeys.join(',') }}
              </el-tag>
              <template v-else>
                <el-tag size="mini" type="danger" style="margin-left: 8px">无主键</el-tag>
                <el-tag v-if="currentTable.autoPkColumn" size="mini" type="primary" style="margin-left: 8px">
                  自增主键 {{ currentTable.autoPkColumn }}（自动生成）
                </el-tag>
              </template>
              <el-tag v-if="currentTable.aiUsed" size="mini" style="margin-left: 8px">AI 生成</el-tag>
            </div>
            <el-alert
              v-for="(w, i) in currentTable.warnings"
              :key="i"
              :title="w"
              type="warning"
              show-icon
              :closable="false"
              style="margin-bottom: 6px"
            />
            <el-row :gutter="8">
              <el-col :span="12">
                <div style="margin-bottom: 4px; color: #909399">Oracle 原始结构</div>
                <el-input
                  :value="currentTable.srcDdl || '（未获取原始 DDL）'"
                  type="textarea"
                  :rows="20"
                  readonly
                />
              </el-col>
              <el-col :span="12">
                <div style="margin-bottom: 4px; color: #909399">
                  MySQL DDL
                  <el-radio-group
                    v-if="currentTable.dstDdlWithPk"
                    v-model="ddlViewMode"
                    size="mini"
                    style="margin-left: 8px"
                  >
                    <el-radio-button label="normal">正常版（可编辑）</el-radio-button>
                    <el-radio-button label="autopk">自增主键版（可编辑）</el-radio-button>
                  </el-radio-group>
                </div>
                <el-input
                  v-if="ddlViewMode === 'autopk'"
                  v-model="currentTable.dstDdlWithPk"
                  type="textarea"
                  :rows="20"
                />
                <el-input v-else v-model="currentTable.dstDdl" type="textarea" :rows="20" />
                <div
                  v-if="ddlViewMode === 'autopk'"
                  style="margin-top: 4px; color: #909399; font-size: 12px"
                >
                  勾选自动主键建表时以本框内容建表：修改过以修改后为准，未修改以自动生成版为准。
                </div>
              </el-col>
            </el-row>
          </el-card>
          <el-alert
            v-else
            title="请在左侧选择一张表查看 DDL"
            type="info"
            :closable="false"
            show-icon
          />
        </el-col>
      </el-row>
    </div>

    <!-- 无主键表：自动主键建表勾选 -->
    <el-card
      v-if="active === 2 && previewResult && previewResult.noPkTableCount > 0"
      shadow="never"
      style="margin-top: 10px"
    >
      <div slot="header">
        <el-checkbox
          :indeterminate="checkedAutoPkCount > 0 && checkedAutoPkCount < noPkTables.length"
          :value="checkedAutoPkCount === noPkTables.length"
          @change="toggleAllAutoPk"
        >无主键表使用自动自增主键建表（{{ checkedAutoPkCount }}/{{ noPkTables.length }}）</el-checkbox>
        <span style="margin-left: 10px; color: #909399; font-size: 12px">
          勾选的表将用自增主键版 DDL 建表；未勾选的表用正常转换版（不含主键）建表，均不再跳过。
        </span>
      </div>
      <el-checkbox-group v-model="checkedAutoPkList" style="max-height: 180px; overflow: auto">
        <el-checkbox v-for="t in noPkTables" :key="t" :label="t" style="width: 260px; margin: 0">
          {{ t }}
        </el-checkbox>
      </el-checkbox-group>
    </el-card>

    <!-- ============ Step 4 执行 ============ -->
    <div v-show="active === 3">
      <div style="margin-bottom: 10px">
        <el-tag>共 {{ execResults.length }}</el-tag>
        <el-tag type="success">成功 {{ execOkCount }}</el-tag>
        <el-tag type="danger">失败 {{ execFailCount }}</el-tag>
        <el-tag type="info">跳过 {{ execSkipCount }}</el-tag>
      </div>
      <el-table v-loading="execLoading" :data="execResults" border height="480" size="small">
        <el-table-column prop="tableName" label="表名" min-width="180" show-overflow-tooltip />
        <el-table-column label="状态" width="90" align="center">
          <template slot-scope="{ row }">
            <el-tag size="mini" :type="execType(row.status)">{{ execLabel(row.status) }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="message" label="信息" show-overflow-tooltip />
        <el-table-column label="耗时" width="100" align="center">
          <template slot-scope="{ row }">{{ row.costMs }} ms</template>
        </el-table-column>
      </el-table>
    </div>

    <div style="margin-top: 20px">
      <el-button v-show="active > 0" @click="prev">上一步</el-button>
      <el-button v-show="active === 0" type="primary" :loading="precheckLoading" @click="runPrecheck">
        下一步：预检
      </el-button>
      <el-button
        v-show="active === 1"
        type="primary"
        :disabled="!canPreview"
        :loading="previewLoading"
        @click="runPreview"
      >下一步：生成 DDL</el-button>
      <el-button
        v-show="active === 2"
        type="primary"
        :loading="execLoading"
        @click="runExecute"
      >执行建表</el-button>
    </div>
  </div>
</template>

<script>
import * as ddlApi from '@/api/ddl-convert'
import { list as jdbcDsList } from '@/api/feige-jdbcDatasource'

export default {
  name: 'DdlConvert',
  data() {
    return {
      active: 0,
      dsQuery: { current: 1, size: 200 },
      srcDsList: [],
      tgtDsList: [],
      schemaList: [],
      tableList: [],
      dbList: [],
      selectedTables: [],
      tablePanelVisible: false,
      tableSearch: '',
      tableMode: 'all',
      form: {
        srcDsId: undefined,
        srcSchema: '',
        tgtDsId: undefined,
        tgtDatabase: ''
      },
      options: {
        charset: 'utf8mb4',
        collate: 'utf8mb4_bin',
        engine: 'InnoDB',
        conflictStrategy: 'IF_NOT_EXISTS',
        lowerCaseTableName: true,
        lowerCaseColumnName: true,
        aiEnabled: true,
        aiForAll: true,
        // AI 每次请求携带表数（1~20）与并行请求数（1~64），提交后端动态生效
        aiBatchSize: 5,
        aiConcurrency: 4,
        aiPrompt: '',
        tablePrefix: '',
        excludeTables: ''
      },
      precheckLoading: false,
      precheckResult: null,
      precheckItems: [],
      previewLoading: false,
      previewResult: null,
      previewItems: [],
      previewPageNum: 1,
      pageSize: 50,
      currentTable: null,
      // tableName -> 用户手工改过的正常版 DDL，翻页时保留
      editedDdl: {},
      // tableName -> 用户手工改过的自增主键版 DDL，翻页时保留
      editedDdlWithPk: {},
      // 预览加载时各表 DDL 初始快照，用于判断"是否真正修改过"
      origDdl: {},
      origDdlWithPk: {},
      // 详情 DDL 视图：normal 正常版（可编辑）/ autopk 自增主键版（可编辑）
      ddlViewMode: 'normal',
      // 勾选"使用自动自增主键建表"的无主键表名
      checkedAutoPkList: [],
      execLoading: false,
      execResults: []
    }
  },
  computed: {
    globalIssues() {
      return this.precheckResult ? this.precheckResult.globalIssues : []
    },
    previewTotal() {
      return this.previewResult ? this.previewResult.total : 0
    },
    canPreview() {
      return !!(this.precheckResult && this.precheckResult.passed)
    },
    execOkCount() {
      return this.execResults.filter(e => e.status === 1).length
    },
    execFailCount() {
      return this.execResults.filter(e => e.status === 2).length
    },
    execSkipCount() {
      return this.execResults.filter(e => e.status === 3).length
    },
    filteredTables() {
      const kw = (this.tableSearch || '').toLowerCase()
      if (!kw) return this.tableList
      return this.tableList.filter(t => t.toLowerCase().indexOf(kw) >= 0)
    },
    noPkTables() {
      return (this.previewResult && this.previewResult.noPkTables) || []
    },
    checkedAutoPkCount() {
      return this.checkedAutoPkList.length
    }
  },
  created() {
    this.getJdbcDs()
  },
  methods: {
    getJdbcDs() {
      jdbcDsList(this.dsQuery).then(response => {
        const records = response.records || []
        this.srcDsList = records.filter(d => d.datasource === 'oracle')
        this.tgtDsList = records.filter(d => d.datasource === 'mysql')
      })
    },
    onSrcDsChange() {
      this.form.srcSchema = ''
      this.schemaList = []
      this.tableList = []
      this.selectedTables = []
      this.tableSearch = ''
      if (!this.form.srcDsId) return
      ddlApi.getSchemas({ srcDsId: this.form.srcDsId }).then(res => {
        this.schemaList = res || []
      })
    },
    onSchemaChange() {
      this.tableList = []
      this.selectedTables = []
      this.tableSearch = ''
      if (!this.form.srcSchema) return
      ddlApi
        .getTables({ srcDsId: this.form.srcDsId, schema: this.form.srcSchema })
        .then(res => {
          this.tableList = res || []
        })
    },
    onTagClose(e, t) {
      // 阻止冒泡触发 popover 显隐，仅移除该表
      e.stopPropagation()
      const i = this.selectedTables.indexOf(t)
      if (i >= 0) this.selectedTables.splice(i, 1)
    },
    pickSelectAllFiltered() {
      this.selectedTables = Array.from(new Set(this.selectedTables.concat(this.filteredTables)))
    },
    pickClearFiltered() {
      const fs = new Set(this.filteredTables)
      this.selectedTables = this.selectedTables.filter(t => !fs.has(t))
    },
    onTgtDsChange() {
      this.form.tgtDatabase = ''
      this.dbList = []
      if (!this.form.tgtDsId) return
      ddlApi.getDatabases({ tgtDsId: this.form.tgtDsId }).then(res => {
        this.dbList = res || []
      })
    },
    buildReq() {
      return {
        srcDsId: this.form.srcDsId,
        srcSchema: this.form.srcSchema,
        tables: this.tableMode === 'custom' ? this.selectedTables : [],
        tgtDsId: this.form.tgtDsId,
        tgtDatabase: this.form.tgtDatabase,
        options: Object.assign({}, this.options, { allTables: this.tableMode === 'all' })
      }
    },
    validateBase() {
      if (!this.form.srcDsId) {
        this.$message.warning('请选择源端 Oracle 数据源')
        return false
      }
      if (!this.form.srcSchema) {
        this.$message.warning('请选择源端 Schema')
        return false
      }
      if (this.tableMode === 'custom' && this.selectedTables.length === 0) {
        this.$message.warning('请至少选择一张表')
        return false
      }
      if (!this.form.tgtDsId || !this.form.tgtDatabase) {
        this.$message.warning('请选择目标端 MySQL 数据源与库')
        return false
      }
      return true
    },
    runPrecheck() {
      if (!this.validateBase()) return
      this.precheckLoading = true
      ddlApi
        .precheck(this.buildReq())
        .then(res => {
          this.precheckResult = res
          this.precheckItems = res.items || []
          if (this.active === 0) this.active = 1
        })
        .catch(() => {})
        .then(() => {
          this.precheckLoading = false
        })
    },
    downloadSqlFile(type) {
      if (!this.previewResult || !this.previewResult.taskId) {
        this.$message.warning('请先生成 DDL 预览')
        return
      }
      const autoPk = type === 'autopk'
      ddlApi.downloadSql({ taskId: this.previewResult.taskId, type: autoPk ? 'autopk' : 'normal' }).then(blob => {
        // 后端错误时返回 JSON 业务码，按文本解析提示
        if (blob.type && blob.type.indexOf('json') !== -1) {
          const reader = new FileReader()
          reader.onload = () => {
            let msg = '下载失败'
            try {
              const res = JSON.parse(reader.result)
              msg = res.msg || msg
            } catch (e) { /* 忽略解析异常 */ }
            this.$message.error(msg)
          }
          reader.readAsText(blob)
          return
        }
        const url = URL.createObjectURL(blob)
        const a = document.createElement('a')
        a.href = url
        a.download = 'ddl-' + (autoPk ? 'autopk-' : 'normal-') +
          (this.form.srcSchema || 'convert') + '-' + Date.now() + '.sql'
        document.body.appendChild(a)
        a.click()
        document.body.removeChild(a)
        URL.revokeObjectURL(url)
      })
    },
    runPreview() {
      this.previewLoading = true
      ddlApi
        .preview(this.buildReq())
        .then(res => {
          this.previewResult = res
          this.previewItems = res.items || []
          this.editedDdl = {}
          this.editedDdlWithPk = {}
          this.origDdl = {}
          this.origDdlWithPk = {}
          this.snapshotItems()
          this.ddlViewMode = 'normal'
          this.checkedAutoPkList = []
          this.previewPageNum = 1
          this.currentTable = this.previewItems.length ? this.previewItems[0] : null
          this.active = 2
        })
        .catch(() => {})
        .then(() => {
          this.previewLoading = false
        })
    },
    // 记录当前页各表 DDL 初始值（diff 基准，翻页切回仍以服务端原始版为准）
    snapshotItems() {
      ;(this.previewItems || []).forEach(item => {
        if (!item || !item.tableName) return
        this.origDdl[item.tableName] = item.dstDdl
        this.origDdlWithPk[item.tableName] = item.dstDdlWithPk
      })
    },
    // 只暂存当前页真正修改过的 DDL（与初始快照不同才保留），改回原样视为未修改
    saveCurrentPageEdits() {
      ;(this.previewItems || []).forEach(item => {
        if (!item || !item.tableName) return
        if (typeof item.dstDdl === 'string' && item.dstDdl !== this.origDdl[item.tableName]) {
          this.editedDdl[item.tableName] = item.dstDdl
        } else {
          delete this.editedDdl[item.tableName]
        }
        if (typeof item.dstDdlWithPk === 'string' && item.dstDdlWithPk !== this.origDdlWithPk[item.tableName]) {
          this.editedDdlWithPk[item.tableName] = item.dstDdlWithPk
        } else {
          delete this.editedDdlWithPk[item.tableName]
        }
      })
    },
    loadPreviewPage(page) {
      if (!this.previewResult) return
      this.saveCurrentPageEdits()
      ddlApi
        .previewPage({ taskId: this.previewResult.taskId, page: page, size: this.pageSize })
        .then(res => {
          this.previewItems = (res || []).map(item => {
            if (!item || !item.tableName) return item
            // 先记初始快照（服务端原始版），再恢复界面修改，保证 diff 基准不被污染
            this.origDdl[item.tableName] = item.dstDdl
            this.origDdlWithPk[item.tableName] = item.dstDdlWithPk
            const edited = this.editedDdl[item.tableName]
            if (edited) item.dstDdl = edited
            const editedPk = this.editedDdlWithPk[item.tableName]
            if (editedPk) item.dstDdlWithPk = editedPk
            return item
          })
          this.ddlViewMode = 'normal'
          this.currentTable = this.previewItems.length ? this.previewItems[0] : null
        })
    },
    onSelectTable(row) {
      if (row) {
        this.currentTable = row
        this.ddlViewMode = 'normal'
      }
    },
    toggleAllAutoPk(val) {
      this.checkedAutoPkList = val ? this.noPkTables.slice() : []
    },
    runExecute() {
      // 先把当前页的修改落下来，否则执行时用的是未修改的内容
      this.saveCurrentPageEdits()
      const autoPkMsg = this.checkedAutoPkCount > 0
        ? '；其中 ' + this.checkedAutoPkCount + ' 张无主键表将使用自增主键版 DDL，其余无主键表使用正常转换版'
        : '；无主键表将使用正常转换版（不含主键）建表'
      this.$confirm(
        '即将在目标库 ' + this.form.tgtDatabase + ' 中建表' + autoPkMsg + '，是否继续？',
        '执行确认',
        { type: 'warning' }
      )
        .then(() => {
          this.execLoading = true
          return ddlApi.execute({
            tgtDsId: this.form.tgtDsId,
            tgtDatabase: this.form.tgtDatabase,
            taskId: this.previewResult.taskId,
            options: Object.assign({}, this.options),
            // 只回传真正改过正常版 DDL 的表（有/无主键均算），其余由服务端从预览缓存取
            items: Object.keys(this.editedDdl).map(k => ({ tableName: k, ddl: this.editedDdl[k] })),
            // 无主键表中改过自增主键版 DDL 的表（勾选自动主键时优先使用）
            autoPkItems: Object.keys(this.editedDdlWithPk).map(k => ({ tableName: k, ddl: this.editedDdlWithPk[k] })),
            // 勾选"使用自动自增主键建表"的无主键表；未勾选的用正常转换版建表
            useAutoPkTables: this.checkedAutoPkList.slice()
          })
        })
        .then(res => {
          if (!res) return
          this.execResults = res
          this.active = 3
          this.$notify({
            title: '执行完成',
            message:
              '成功 ' + this.execOkCount + '，失败 ' + this.execFailCount + '，跳过 ' + this.execSkipCount,
            type: this.execFailCount > 0 ? 'warning' : 'success',
            duration: 0
          })
        })
        .catch(() => {})
        .then(() => {
          this.execLoading = false
        })
    },
    copyCurrentDdl() {
      this.copy(this.currentTable ? this.currentTable.dstDdl : '')
    },
    copyCurrentDrop() {
      if (!this.currentTable) return
      const name = this.currentTable.tableName.toLowerCase()
      this.copy('DROP TABLE IF EXISTS `' + this.form.tgtDatabase + '`.`' + name + '`;')
    },
    copy(text) {
      if (!text) return
      const el = document.createElement('textarea')
      el.value = text
      document.body.appendChild(el)
      el.select()
      document.execCommand('copy')
      document.body.removeChild(el)
      this.$message.success('已复制')
    },
    prev() {
      if (this.active > 0) this.active -= 1
    },
    levelType(level) {
      if (level === 'BLOCK') return 'danger'
      if (level === 'WARN') return 'warning'
      return 'success'
    },
    execType(status) {
      if (status === 2) return 'danger'
      if (status === 3) return 'info'
      return 'success'
    },
    execLabel(status) {
      if (status === 2) return '失败'
      if (status === 3) return '跳过'
      return '成功'
    }
  }
}
</script>

<style scoped>
.table-pick-trigger {
  width: 100%;
  min-height: 32px;
  padding: 2px 24px 2px 6px;
  border: 1px solid #DCDFE6;
  border-radius: 4px;
  background: #fff;
  cursor: pointer;
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  position: relative;
  box-sizing: border-box;
}
.table-pick-trigger:hover { border-color: #C0C4CC; }
.table-pick-placeholder { color: #C0C4CC; font-size: 12px; }
.table-pick-arrow {
  position: absolute;
  right: 8px;
  top: 50%;
  margin-top: -7px;
  color: #C0C4CC;
  font-size: 14px;
  transition: transform 0.3s;
}
.table-pick-arrow.is-reverse { transform: rotateZ(180deg); }
.table-pick-toolbar { display: flex; gap: 8px; }
.table-pick-list {
  max-height: 280px;
  overflow: auto;
  margin-top: 8px;
  border-top: 1px solid #EBEEF5;
}
.table-pick-item { padding: 3px 6px; border-radius: 3px; }
.table-pick-item:hover { background: #F5F7FA; }
.table-pick-empty {
  padding: 16px 0;
  color: #909399;
  font-size: 12px;
  text-align: center;
}
.table-pick-footer {
  margin-top: 8px;
  color: #909399;
  font-size: 12px;
  text-align: right;
}
</style>
