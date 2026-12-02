package com.example.greeting;

public final class Greeting {
    private Greeting() {}

    public static String of(String name) {
        return "Hello, " + name + "!";
    }
}
