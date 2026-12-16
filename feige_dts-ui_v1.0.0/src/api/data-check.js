import request from '@/utils/request'

// 一致性校验

// 创建任务
export function createTask(data) {
  return request({
    url: '/api/datacheck/task',
    method: 'post',
    data
  })
}

// 更新任务
export function updateTask(data) {
  return request({
    url: '/api/datacheck/task',
    method: 'put',
    data
  })
}

// 删除任务
export function deleteTask(id) {
  return request({
    url: '/api/datacheck/task/' + id,
    method: 'delete'
  })
}

// 任务分页
export function taskPage(params) {
  return request({
    url: '/api/datacheck/task/page',
    method: 'get',
    params
  })
}

// 任务详情
export function taskDetail(id) {
  return request({
    url: '/api/datacheck/task/' + id,
    method: 'get'
  })
}

// 源端 schema/database 列表
export function getSchemas(params) {
  return request({
    url: '/api/datacheck/schemas',
    method: 'get',
    params
  })
}

// 目标端 database 列表
export function getDatabases(params) {
  return request({
    url: '/api/datacheck/databases',
    method: 'get',
    params
  })
}

// 源端表清单
export function getTables(params) {
  return request({
    url: '/api/datacheck/tables',
    method: 'get',
    params
  })
}

// 目标端表清单（表映射同名预填用）
export function getTgtTables(params) {
  return request({
    url: '/api/datacheck/tgt-tables',
    method: 'get',
    params
  })
}

// 指定表字段清单（字段映射向导用，源/目标端通用）
export function getColumns(params) {
  return request({
    url: '/api/datacheck/columns',
    method: 'get',
    params
  })
}

// 启动执行
export function startRun(taskId, data) {
  return request({
    url: '/api/datacheck/run/' + taskId,
    method: 'post',
    data: data || {}
  })
}

// 执行历史分页
export function runPage(params) {
  return request({
    url: '/api/datacheck/run/page',
    method: 'get',
    params
  })
}

// 执行进度 + 汇总
export function runProgress(runId) {
  return request({
    url: '/api/datacheck/run/' + runId,
    method: 'get'
  })
}

// 取消执行
export function cancelRun(runId) {
  return request({
    url: '/api/datacheck/run/' + runId + '/cancel',
    method: 'post'
  })
}

// 表级对比明细分页
export function tableResults(params) {
  return request({
    url: '/api/datacheck/run/' + params.runId + '/tables',
    method: 'get',
    params
  })
}

// 下载报告
export function downloadReport(runId) {
  return request({
    url: '/api/datacheck/run/' + runId + '/report',
    method: 'get',
    responseType: 'blob'
  })
}

// 差异主键明细分页
export function diffRows(params) {
  return request({
    url: '/api/datacheck/run/' + params.runId + '/diffs',
    method: 'get',
    params
  })
}

// 手动修复指定表（返回修复批次 id）
export function startRepair(taskId, data) {
  return request({
    url: '/api/datacheck/task/' + taskId + '/repair',
    method: 'post',
    data
  })
}

// 修复批次进度
export function repairProgress(batchId) {
  return request({
    url: '/api/datacheck/repair/progress/' + batchId,
    method: 'get'
  })
}

// 取消修复批次
export function cancelRepair(batchId) {
  return request({
    url: '/api/datacheck/repair/' + batchId + '/cancel',
    method: 'post'
  })
}

// 修复记录分页
export function repairPage(params) {
  return request({
    url: '/api/datacheck/repair/page',
    method: 'get',
    params
  })
}
