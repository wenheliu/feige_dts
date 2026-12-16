<template>
  <div class="dashboard-editor-container">
    <panel-group
      :datasource-count="dashboardData.datasourceCount"
      :datacheck-task-count="dashboardData.datacheckTaskCount"
      :ddl-convert-count="dashboardData.ddlConvertCount"
      :migrate-task-count="dashboardData.migrateTaskCount"
    />

    <el-row class="chart-toolbar">
      <el-date-picker
        v-model="dateRange"
        type="daterange"
        range-separator="至"
        start-placeholder="开始日期"
        end-placeholder="结束日期"
        value-format="yyyy-MM-dd"
        :picker-options="pickerOptions"
        :clearable="false"
        @change="handleDateChange"
      />
    </el-row>

    <el-row :gutter="32">
      <el-col :xs="24" :sm="24" :lg="12">
        <div class="chart-wrapper">
          <div class="chart-title">一致性校验 成功/失败</div>
          <line-chart :chart-data="dashboardData.datacheckChart" />
        </div>
      </el-col>
      <el-col :xs="24" :sm="24" :lg="12">
        <div class="chart-wrapper">
          <div class="chart-title">数据迁移 成功/失败</div>
          <line-chart :chart-data="dashboardData.migrateChart" />
        </div>
      </el-col>
    </el-row>
  </div>
</template>

<script>
import PanelGroup from './components/PanelGroup'
import LineChart from './components/LineChart'
import { dashboard } from '@/api/dashborad'

function formatDate(date) {
  const y = date.getFullYear()
  const m = String(date.getMonth() + 1).padStart(2, '0')
  const d = String(date.getDate()).padStart(2, '0')
  return `${y}-${m}-${d}`
}

function rangeStr(days) {
  const end = new Date()
  const start = new Date()
  start.setTime(start.getTime() - 3600 * 1000 * 24 * (days - 1))
  return [formatDate(start), formatDate(end)]
}

function rangeDate(days) {
  const end = new Date()
  const start = new Date()
  start.setTime(start.getTime() - 3600 * 1000 * 24 * (days - 1))
  return [start, end]
}

function emptyChart() {
  return { dayList: [], successData: [], failData: [] }
}

export default {
  name: 'DashboardAdmin',
  components: {
    PanelGroup,
    LineChart
  },
  data() {
    return {
      dateRange: rangeStr(7),
      dashboardData: {
        datasourceCount: 0,
        datacheckTaskCount: 0,
        ddlConvertCount: 0,
        migrateTaskCount: 0,
        datacheckChart: emptyChart(),
        migrateChart: emptyChart()
      },
      pickerOptions: {
        shortcuts: [
          { text: '最近7天', onClick: (picker) => picker.$emit('pick', rangeDate(7)) },
          { text: '最近30天', onClick: (picker) => picker.$emit('pick', rangeDate(30)) },
          { text: '最近90天', onClick: (picker) => picker.$emit('pick', rangeDate(90)) }
        ]
      }
    }
  },
  created() {
    this.fetchData()
  },
  methods: {
    handleDateChange() {
      this.fetchData()
    },
    fetchData() {
      const [startDate, endDate] = this.dateRange || []
      dashboard({ startDate, endDate }).then(data => {
        if (data) {
          this.dashboardData = data
        }
      })
    }
  }
}
</script>

<style lang="scss" scoped>
.dashboard-editor-container {
  padding: 32px;
  background-color: rgb(240, 242, 245);
  position: relative;

  .github-corner {
    position: absolute;
    top: 0px;
    border: 0;
    right: 0;
  }

  .chart-toolbar {
    text-align: right;
    margin-bottom: 16px;
  }

  .chart-wrapper {
    background: #fff;
    padding: 16px 16px 0;
    margin-bottom: 32px;

    .chart-title {
      font-size: 14px;
      font-weight: 600;
      color: rgba(0, 0, 0, 0.65);
      margin-bottom: 8px;
    }
  }
}

@media (max-width:1024px) {
  .chart-wrapper {
    padding: 8px;
  }
}
</style>
