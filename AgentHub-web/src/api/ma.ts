/**
 * 多智能体方案接口。所属域：前端 agent。
 *
 * <p>路径沿用 `/api/agent/multi-agents`：后端已从「ROUTER 只读聚合」演进为
 * ma_def 方案 CRUD，前端入口不换，避免菜单与深链大改。
 */
import request from '@/utils/request'
import type { PageResult, Result } from '@/types'
import type { MaDefDetail, MaDefRow, MaDefSave, MaJudgeModelOption, MaRunTimeoutBound } from '@/types/ma'

/**
 * 方案整次超时的平台默认与硬顶。
 *
 * <p>失败按普通请求处理：拦截器照常给中文错误，调用方在 {@code loadRunTimeoutBound} 里兜底。
 *
 * @return 默认毫秒与硬顶毫秒，页面不另写死一套
 */
export function getMaRunTimeoutBound() {
  return request.get<Result<MaRunTimeoutBound>>('/api/agent/multi-agents/runtime-limits')
}

/**
 * 分页查询方案。
 *
 * @param params 页码/条数/关键字/启停/模板（方案已与 Agent 根断开，不再有绑根筛选）
 * @return 方案列表行
 */
export function pageMaDefs(params: {
  current: number
  size: number
  keyword?: string
  enabled?: number
  template?: string
}) {
  return request.get<Result<PageResult<MaDefRow>>>('/api/agent/multi-agents', { params })
}

/**
 * 方案详情，含配置与候选。
 *
 * @param id 方案主键
 * @return 详情
 */
export function getMaDef(id: number) {
  return request.get<Result<MaDefDetail>>(`/api/agent/multi-agents/${id}`)
}

/**
 * 判路由模型下拉：启用中、用途属于对话形态的实例。
 *
 * <p>对话路由（对话入口）与普通场景 Router 共用同一份候选；页面用它在方案编辑页配置
 * {@code config.maJudgeModelInstanceId}，不再需要单独的入口模型接口。
 *
 * @return 可选实例列表（按 ma:def:view 鉴权，不要求模型中心权限）
 */
export function listMaJudgeModels() {
  return request.get<Result<MaJudgeModelOption[]>>('/api/agent/multi-agents/judge-models')
}

/**
 * 入口预处理视觉模型下拉：启用中、用途为 VISION 的实例。
 *
 * @return 可选实例
 */
export function listMaVisionModels() {
  return request.get<Result<MaJudgeModelOption[]>>('/api/agent/multi-agents/vision-models')
}

/**
 * 入口预处理语音识别模型下拉：启用中、用途为 ASR 的实例。
 *
 * @return 可选实例
 */
export function listMaAsrModels() {
  return request.get<Result<MaJudgeModelOption[]>>('/api/agent/multi-agents/asr-models')
}

/**
 * 新建方案。
 *
 * @param data 方案 + 配置 + 候选
 * @return 新建后的列表行
 */
export function createMaDef(data: MaDefSave) {
  return request.post<Result<MaDefRow>>('/api/agent/multi-agents', data)
}

/**
 * 更新方案；候选整份替换。
 *
 * @param id   方案主键
 * @param data 方案 + 配置 + 候选
 * @return 更新后的列表行
 */
export function updateMaDef(id: number, data: MaDefSave) {
  return request.put<Result<MaDefRow>>(`/api/agent/multi-agents/${id}`, data)
}

/**
 * 启停方案。
 *
 * @param id      方案主键
 * @param enabled 1 启用 / 0 停用
 */
export function changeMaDefEnabled(id: number, enabled: number) {
  return request.put<Result<void>>(`/api/agent/multi-agents/${id}/enabled`, { enabled })
}

/**
 * 删除方案（物理删除，候选一并清理；绑定的 ROUTER 保持现状）。
 *
 * @param id 方案主键
 */
export function deleteMaDef(id: number) {
  return request.delete<Result<void>>(`/api/agent/multi-agents/${id}`)
}
