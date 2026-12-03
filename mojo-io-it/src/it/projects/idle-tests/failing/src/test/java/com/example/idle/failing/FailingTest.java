package com.example.idle.failing;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class FailingTest {
    @Test
    void fails() {
        assertEquals(3, 1 + 1);
    }
}
