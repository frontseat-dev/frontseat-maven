package com.example.greeting;

public final class Greeting {
    private Greeting() {}

    public static String of(String name) {
        org.eclipse.core.runtime.Assert.isNotNull(name);
        return "Hello, " + name + "!";
    }
}
