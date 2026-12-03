package com.example.idle.integration;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class GreetingIT {
    @Test
    void greets() {
        assertEquals("hello", "hel" + "lo");
    }
}
