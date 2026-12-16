import request from '@/utils/request'

// DDL 转换

// 源端 schema 列表
export function getSchemas(params) {
  return request({
    url: '/api/ddl/schemas',
    method: 'get',
    params
  })
}

// 指定 schema 下的表
export function getTables(params) {
  return request({
    url: '/api/ddl/tables',
    method: 'get',
    params
  })
}

// 目标端 MySQL 库列表
export function getDatabases(params) {
  return request({
    url: '/api/ddl/databases',
    method: 'get',
    params
  })
}

// 迁移前置检查（表多时拉元数据较慢，放宽到 120s）
export function precheck(data) {
  return request({
    url: '/api/ddl/precheck',
    method: 'post',
    data,
    timeout: 120000
  })
}

// 生成 DDL 预览（AI 转换为长耗时接口，放宽到 600s）
export function preview(data) {
  return request({
    url: '/api/ddl/preview',
    method: 'post',
    data,
    timeout: 600000
  })
}

// 按页取预览结果
export function previewPage(params) {
  return request({
    url: '/api/ddl/previewPage',
    method: 'get',
    params
  })
}

// 在目标端执行建表（表多时批量执行较慢，放宽到 600s）
export function execute(data) {
  return request({
    url: '/api/ddl/execute',
    method: 'post',
    data,
    timeout: 600000
  })
}

// 下载转换结果 SQL 文件
export function downloadSql(params) {
  return request({
    url: '/api/ddl/download',
    method: 'get',
    params,
    responseType: 'blob'
  })
}
