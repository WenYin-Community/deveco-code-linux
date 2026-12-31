import type { MarkdownTableOptions } from "@opentui/core"

/**
 * Shared table options for `<markdown>` blocks.
 *
 * opentui 的 word 换行在续行起始列偏移为奇数时会把宽字符（CJK）少算一列，
 * 压缩表格列宽时换行处会重复上一个字（如"可写"显示成"根可/可写"）；
 * char 换行不受该问题影响，所以表格统一使用 char 换行。
 */
export const markdownTableOptions: MarkdownTableOptions = {
  style: "grid",
  wrapMode: "char",
}
