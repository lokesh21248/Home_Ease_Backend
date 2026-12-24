package com.homeease.backend.payment;

import org.junit.jupiter.api.Test;

class HyperswitchSandboxClientTest {
    @Test void sandboxTransportAndWebhookChecks() throws Exception {
        HyperswitchSandboxClientCheck.main(new String[0]);
    }
}
