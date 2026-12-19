package sample.continuation.app;

import sample.continuation.lib.Lib;

public final class App {
    private App() {}

    public static void main(String[] args) {
        System.out.println(Lib.greeting());
    }
}
