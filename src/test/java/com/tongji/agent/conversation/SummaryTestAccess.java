package com.tongji.agent.conversation;

import com.fasterxml.jackson.databind.JsonNode;
import com.tongji.agent.security.ReferencedResource;
import java.io.IOException;
import java.util.List;
import java.util.Set;

public final class SummaryTestAccess {
    private SummaryTestAccess() {}

    public static final class Job {
        private final AgentSummaryService.Job delegate;

        private Job(AgentSummaryService.Job delegate) {
            this.delegate = delegate;
        }

        public long fence() {
            return delegate.fence();
        }
    }

    public static Job claim(AgentSummaryService service) {
        var job = service.claim();
        return job == null ? null : new Job(job);
    }

    public static void process(AgentSummaryService service, Job job) {
        service.process(job.delegate);
    }

    public static String complete(AgentSummaryClient client, String input) {
        return client.complete(input);
    }

    public static void fail(AgentSummaryService service, Job job, String reason) {
        service.fail(job.delegate, reason);
    }

    public static String validate(AgentSummaryService service, String raw, Set<ReferencedResource> refs,
                                  List<JsonNode> reports) throws IOException {
        return service.validate(raw, refs, reports);
    }
}
