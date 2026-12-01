package com.example.evaluation.runtime;

import static org.junit.jupiter.api.Assertions.fail;

import org.junit.jupiter.api.Test;

class NeverRunTest {
    @Test
    void isSkipped() {
        fail("this module's tests are skipped");
    }
}
