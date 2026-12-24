package com.taxpilot.rules;

import java.util.UUID;

/** Published in a system transaction when a rule version becomes active. {@code amendment} is false for a first approval. */
public record RuleApprovedEvent(UUID ruleId, UUID versionId, boolean amendment) {
}
