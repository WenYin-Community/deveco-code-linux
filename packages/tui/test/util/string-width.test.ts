import { expect, test } from "bun:test"
import { stringWidth } from "../../src/util/string-width"

test("stringWidth measures ascii and wide characters", () => {
  expect(stringWidth("abc")).toBe(3)
  expect(stringWidth("中文")).toBe(4)
  expect(stringWidth("a中")).toBe(3)
  expect(stringWidth("")).toBe(0)
})
