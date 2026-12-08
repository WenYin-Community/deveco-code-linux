export * as ConfigCommandV1 from "./command"

import { Schema } from "effect"

export const Info = Schema.Struct({
  template: Schema.String,
  description: Schema.optional(Schema.String),
  agent: Schema.optional(Schema.String),
  model: Schema.optional(Schema.String),
  variant: Schema.optional(Schema.String),
  subtask: Schema.optional(Schema.Boolean),
  // DevEco extension: run the command as a goal loop session. Hosts without a
  // loop kernel drop the field and execute the command once.
  loop: Schema.optional(Schema.Boolean),
})
export type Info = Schema.Schema.Type<typeof Info>
