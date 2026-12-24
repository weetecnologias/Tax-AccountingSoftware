package com.taxpilot.banking;

import java.util.Map;
import java.util.UUID;

import org.springframework.stereotype.Component;

import com.taxpilot.jobs.JobHandler;
import com.taxpilot.jobs.RunAs;

/** Imports a long statement in the background, as the person who uploaded it. */
@Component
class StatementImportJob implements JobHandler {

    static final String TYPE = "BANK_IMPORT";

    private final StatementUploads uploads;
    private final RunAs runAs;

    StatementImportJob(StatementUploads uploads, RunAs runAs) {
        this.uploads = uploads;
        this.runAs = runAs;
    }

    @Override
    public String type() {
        return TYPE;
    }

    @Override
    public Map<String, ?> run(Job job) throws Exception {
        UUID upload = UUID.fromString(job.payload().get("uploadId").asString());
        return runAs.user(job.createdBy(), () -> uploads.importStored(upload));
    }
}
