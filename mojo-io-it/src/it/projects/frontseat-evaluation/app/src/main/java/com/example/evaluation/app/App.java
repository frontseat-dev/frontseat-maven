package com.example.evaluation.app;

import com.example.evaluation.lib.Greeting;

public final class App {
    private App() {}

    public static String greeting() {
        return Greeting.of("app");
    }
}
