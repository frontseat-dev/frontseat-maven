package com.example.evaluation.lib;

public final class Greeting {
    private Greeting() {}

    public static String of(String name) {
        return "Hello, " + name + "!";
    }
}
