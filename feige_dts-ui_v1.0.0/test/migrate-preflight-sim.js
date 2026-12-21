/* 迁移预检前端离线模拟：不访问网络、不依赖 Vue/真实数据库。 */
'use strict'

function acceptResults(results, selectedSources) {
  if (!Array.isArray(results) || results.length !== selectedSources.length) return false
  const selected = new Set(selectedSources.map(s => String(s).toUpperCase()))
  const returned = new Set()
  for (const item of results) {
    if (!item || !item.srcTable || !item.table || !Number.isFinite(Number(item.rows)) || Number(item.rows) < 0) return false
    returned.add(String(item.srcTable).toUpperCase())
  }
  return returned.size === selected.size && Array.from(selected).every(s => returned.has(s))
}

function run() {
  console.assert(!acceptResults([], ['SRC_A']), '空结果必须拒绝')
  console.assert(!acceptResults([{ srcTable: 'SRC_A', table: 'TGT_A', rows: 'unknown' }], ['SRC_A']), '无效 rows 必须拒绝')
  console.assert(!acceptResults([{ srcTable: 'OTHER', table: 'TGT_A', rows: 0 }], ['SRC_A']), '缺少选中源表必须拒绝')
  console.assert(acceptResults([{ srcTable: 'SRC_A', table: 'TGT_A', rows: 1 }], ['SRC_A']), '有效非空结果应进入确认')
  console.assert(acceptResults([{ srcTable: 'SRC_A', table: 'TGT_A', rows: 0 }, { srcTable: 'SRC_B', table: 'TGT_B', rows: 0 }], ['SRC_A', 'SRC_B']), '异名映射按源表匹配')
  console.log('migrate-preflight-sim: PASS')
}

if (require.main === module) run()
module.exports = { acceptResults }
