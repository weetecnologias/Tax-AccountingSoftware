package com.taxpilot.jobs;

import java.util.Map;
import java.util.UUID;

import tools.jackson.databind.JsonNode;

/** Does one kind of background work. It may run more than once, so a repeat must be harmless. */
public interface JobHandler {

    record Job(UUID id, UUID organisationId, UUID clientId, UUID createdBy, JsonNode payload, int attempt, java.util.function.Consumer<String> progress) {
    }

    String type();

    /** Throw ApiException when trying again cannot help; any other exception is retried. */
    Map<String, ?> run(Job job) throws Exception;

    /** True when the payload holds something that should not stay in the database after the job ends. */
    default boolean clearPayload() {
        return false;
    }
}
