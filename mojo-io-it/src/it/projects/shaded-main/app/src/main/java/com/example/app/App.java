package com.example.app;

import com.example.lib.Greeting;

public final class App {
    private App() {}

    public static Class<?> shaded() {
        return shaded.org.apiguardian.api.API.class;
    }

    public static String greeting() {
        return Greeting.of("app");
    }
}
