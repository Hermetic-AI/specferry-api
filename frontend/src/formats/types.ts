/**
 * 格式转换公共类型（src/formats 纯函数库的统一契约）。
 * 设计精神（docs/00 §5.2）：每种声称支持的格式有双向样例与损失清单——
 * 转换函数不抛异常，一律返回结果 + warnings / skipped，UI 据实展示损失。
 */
import type { ApiItem } from '@/mocks/apis'
import type { Environment } from '@/mocks/project'

/**
 * 导出 / 转换结果。
 * - text：字符串形态产物（JSON / YAML / cURL / Markdown 等文本）
 * - data：结构化产物（如 Postman collection 对象），与 text 至少有一者
 * - warnings：转换过程中的信息性提示（近似转换、字段改写等）
 * - skipped：被跳过的接口清单（含原因），即"损失清单"
 */
export interface ConversionResult {
  text?: string
  data?: unknown
  warnings: string[]
  skipped: string[]
}

/**
 * 导入解析预览：解析成功后先给用户过目，确认后才写集合。
 * - apis：归一化后的接口条目（可直接交给 apis.importItems）
 * - envsHint：文档声明的服务器 / 环境提示（如 OpenAPI servers[0]），仅提示不落盘
 * - warnings：解析时的近似转换与剔除说明
 */
export interface ImportPreview {
  apis: ApiItem[]
  envsHint?: string
  /** 文件携带的环境变量定义（SpecFerry v2；确认导入时合并/替换到 project store） */
  envs?: Environment[]
  warnings: string[]
}
