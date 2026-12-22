package sample.release.app;

import sample.release.lib.Lib;

public final class App {
    private App() {}

    public static void main(String[] args) {
        System.out.println("app on " + Lib.name());
    }
}
