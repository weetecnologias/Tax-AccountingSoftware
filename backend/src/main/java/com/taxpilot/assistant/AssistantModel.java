package com.taxpilot.assistant;

import java.time.Duration;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import com.anthropic.client.AnthropicClient;
import com.anthropic.client.okhttp.AnthropicOkHttpClient;
import com.anthropic.core.JsonValue;
import com.anthropic.errors.AnthropicException;
import com.anthropic.errors.AnthropicServiceException;
import com.anthropic.errors.RateLimitException;
import com.anthropic.models.beta.AnthropicBeta;
import com.anthropic.models.beta.messages.BetaJsonOutputFormat;
import com.anthropic.models.beta.messages.BetaMessage;
import com.anthropic.models.beta.messages.BetaOutputConfig;
import com.anthropic.models.beta.messages.BetaStopReason;
import com.anthropic.models.beta.messages.MessageCreateParams;
import com.taxpilot.common.ApiException;

/** The language model behind the assistant. */
public interface AssistantModel {

    record Reply(String text, String model, long inputTokens, long outputTokens) {
    }

    /** True when the operator has switched the assistant on for this server. */
    boolean available();

    Reply ask(String system, String message);

    /** An answer in the shape of a JSON schema. The caller still has to check what it says. */
    Reply askJson(String system, String message, Map<String, ?> schema);

    /** Claude. Credentials come from the server's environment (ANTHROPIC_API_KEY), never from the database or the browser. */
    @Component
    class Claude implements AssistantModel {

        private static final Logger log = LoggerFactory.getLogger(Claude.class);

        private final boolean enabled;
        private final String model;
        private volatile AnthropicClient client;

        Claude(@Value("${taxpilot.assistant.enabled:false}") boolean enabled, @Value("${taxpilot.assistant.model:claude-opus-5-6}") String model) {
            this.enabled = enabled;
            this.model = model;
        }

        @Override
        public boolean available() {
            return enabled;
        }

        private synchronized AnthropicClient client() {
            if (client == null) client = AnthropicOkHttpClient.builder().fromEnv().timeout(Duration.ofMinutes(3)).build();
            return client;
        }

        @Override
        public Reply ask(String system, String message) {
            return send(system, message, BetaOutputConfig.builder().effort(BetaOutputConfig.Effort.MEDIUM).build());
        }

        @Override
        public Reply askJson(String system, String message, Map<String, ?> schema) {
            BetaJsonOutputFormat.Schema.Builder s = BetaJsonOutputFormat.Schema.builder();
            schema.forEach((k, v) -> s.putAdditionalProperty(k, JsonValue.from(v)));
            return send(system, message, BetaOutputConfig.builder().effort(BetaOutputConfig.Effort.MEDIUM).format(BetaJsonOutputFormat.builder().schema(s.build()).build()).build());
        }

        private Reply send(String system, String message, BetaOutputConfig output) {
            MessageCreateParams params = MessageCreateParams.builder().model(model).maxTokens(16000L).system(system).addUserMessage(message)
                    .outputConfig(output)
                    .addBeta(AnthropicBeta.SERVER_SIDE_FALLBACK_2026_07_01).fallbacksDefault().build();
            BetaMessage r;
            try {
                r = client().beta().messages().create(params);
            } catch (RateLimitException e) {
                throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "ASSISTANT_BUSY", "The assistant is busy. Try again in a minute.");
            } catch (AnthropicServiceException e) {
                log.error("Assistant request failed with status {}", e.statusCode());
                throw new ApiException(HttpStatus.BAD_GATEWAY, "ASSISTANT_FAILED", "The assistant could not answer. Ask the platform administrator to check its setup.");
            } catch (AnthropicException e) {
                log.error("Assistant could not be reached: {}", e.getClass().getSimpleName());
                throw new ApiException(HttpStatus.BAD_GATEWAY, "ASSISTANT_UNREACHABLE", "The assistant could not be reached. Try again later.");
            }
            BetaStopReason stop = r.stopReason().orElse(null);
            String text = r.content().stream().flatMap(b -> b.text().stream()).map(t -> t.text()).reduce("", String::concat).strip();
            if (BetaStopReason.SCHEMA_ENFORCEMENT_FAILED.equals(stop) || output.format().isPresent() && BetaStopReason.MAX_TOKENS.equals(stop)) throw new ApiException(HttpStatus.BAD_GATEWAY, "BAD_FORMAT", "The assistant's answer was not complete.");
            if (BetaStopReason.REFUSAL.equals(stop) || text.isEmpty()) throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "NO_ANSWER", "The assistant did not answer this question. Try wording it differently.");
            if (BetaStopReason.MAX_TOKENS.equals(stop)) text += "\n\n(The answer was cut off because it was too long.)";
            return new Reply(text, r.model().asString(), r.usage().inputTokens(), r.usage().outputTokens());
        }
    }
}
