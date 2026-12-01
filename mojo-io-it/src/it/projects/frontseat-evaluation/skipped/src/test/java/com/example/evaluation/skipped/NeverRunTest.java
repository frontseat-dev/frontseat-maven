package com.example.evaluation.skipped;

import static org.junit.jupiter.api.Assertions.fail;

import org.junit.jupiter.api.Test;

class NeverRunTest {
    @Test
    void isSkipped() {
        fail("this module's tests are skipped");
    }
}
