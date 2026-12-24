package com.taxpilot.assistant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.Map;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import com.taxpilot.AccountingTestSupport;

/** The model is replaced here: these checks are about when it may be asked and what leaves the server. */
class AssistantIT extends AccountingTestSupport {

    @MockitoBean
    private AssistantModel model;

    @Test
    void offByDefaultAndIdentifiersStayHere() throws Exception {
        Map<String, Object> q = Map.of("clientId", clientId, "question", "Is Acme Traders " + clientPan + " with GSTIN " + gstin("29", clientPan) + " and mail a.b@example.com, phone 9876543210 late on GST?");
        mvc.perform(authed(post("/api/v1/assistant/ask"), accountant.token()).content(body(q))).andExpect(status().isConflict());
        mvc.perform(authed(put("/api/v1/assistant"), admin()).content(body(Map.of("enabled", true)))).andExpect(status().isConflict()); // not set up on the server
        when(model.available()).thenReturn(true);
        when(model.ask(anyString(), anyString())).thenReturn(new AssistantModel.Reply("Check GSTR-3B.", "test-model", 10, 5));
        mvc.perform(authed(put("/api/v1/assistant"), accountant.token()).content(body(Map.of("enabled", true)))).andExpect(status().isForbidden());
        mvc.perform(authed(put("/api/v1/assistant"), admin()).content(body(Map.of("enabled", true)))).andExpect(status().isOk());
        mvc.perform(authed(post("/api/v1/assistant/ask"), accountant.token()).content(body(q))).andExpect(status().isOk());
        ArgumentCaptor<String> sent = ArgumentCaptor.forClass(String.class);
        verify(model).ask(anyString(), sent.capture());
        assertThat(sent.getValue()).doesNotContain(clientPan, "Acme", "example.com", "9876543210").contains("[client]", "GST.RATES", "Rule ");
        assertThat(getJson("/api/v1/assistant/history", accountant.token()).get(0).get("answer").asString()).isEqualTo("Check GSTR-3B.");
        assertThat(getJson("/api/v1/assistant/history", partner.token())).isEmpty();
    }
}
