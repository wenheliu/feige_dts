import request from '@/utils/request'

// 数据迁移（一期：全量，双向 Oracle↔MySQL）

// 创建任务
export function createTask(data) {
  return request({
    url: '/api/migrate/task',
    method: 'post',
    data
  })
}

// 更新任务
export function updateTask(data) {
  return request({
    url: '/api/migrate/task',
    method: 'put',
    data
  })
}

// 删除任务
export function deleteTask(id) {
  return request({
    url: '/api/migrate/task/' + id,
    method: 'delete'
  })
}

// 一键复制任务（配置原样，重置执行状态，仅可改任务名）
export function copyTask(id, taskName) {
  return request({
    url: '/api/migrate/task/' + id + '/copy',
    method: 'post',
    params: { taskName }
  })
}

// 任务分页
export function taskPage(params) {
  return request({
    url: '/api/migrate/task/page',
    method: 'get',
    params
  })
}

// 任务详情
export function taskDetail(id) {
  return request({
    url: '/api/migrate/task/' + id,
    method: 'get'
  })
}

// schema（Oracle）/ database（MySQL）列表
export function getSchemas(params) {
  return request({
    url: '/api/migrate/schemas',
    method: 'get',
    params
  })
}

// 源端表清单（自动识别主键）。大 schema 千表级较慢，单独放宽超时
export function getTables(params) {
  return request({
    url: '/api/migrate/tables',
    method: 'get',
    params,
    timeout: 120000
  })
}

// 指定表字段清单（源/目标端通用，供字段映射向导）
export function getColumns(params) {
  return request({
    url: '/api/migrate/columns',
    method: 'get',
    params
  })
}

// 启动全量迁移
export function startRun(taskId, options) {
  return request({
    url: '/api/migrate/run/' + taskId,
    method: 'post',
    data: options || undefined
  })
}

// 续传增量（从断点 SCN 继续，不重新全量）
export function resumeIncr(taskId) {
  return request({
    url: '/api/migrate/run/' + taskId + '/resume-incr',
    method: 'post'
  })
}

// 重跑指定表（生成新 run，只跑选中表）
export function retryRun(taskId, tables, options) {
  return request({
    url: '/api/migrate/run/' + taskId + '/retry',
    method: 'post',
    data: Object.assign({ tables }, options || {})
  })
}

// 执行历史分页
export function runPage(params) {
  return request({
    url: '/api/migrate/run/page',
    method: 'get',
    params
  })
}

// 执行进度 + 汇总
export function runProgress(runId) {
  return request({
    url: '/api/migrate/run/' + runId,
    method: 'get'
  })
}

// 取消执行（增量 run 为暂停，可断点续传）
export function cancelRun(runId) {
  return request({
    url: '/api/migrate/run/' + runId + '/cancel',
    method: 'post'
  })
}

// 终止增量执行（终态 STOPPED，任务禁止再启动；SCN 保留展示）
export function terminateRun(runId) {
  return request({
    url: '/api/migrate/run/' + runId + '/terminate',
    method: 'post'
  })
}

// 表级进度明细
export function tableResults(params) {
  return request({
    url: '/api/migrate/run/' + params.runId + '/tables',
    method: 'get',
    params
  })
}

// 全量启动前检查：目标端各映射表是否为空（供二次确认提示）
export function targetRowCounts(taskId, sourceTables) {
  if (Array.isArray(sourceTables)) {
    return request({
      url: '/api/migrate/task/' + taskId + '/target-rowcounts',
      method: 'post',
      data: sourceTables
    })
  }
  return request({
    url: '/api/migrate/task/' + taskId + '/target-rowcounts',
    method: 'get'
  })
}
