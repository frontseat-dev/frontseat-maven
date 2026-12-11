package sample.app;

import sample.lib.Greeting;

public final class App {

    private App() {}

    public static void main(String[] args) {
        System.out.println(Greeting.to(args.length > 0 ? args[0] : "world"));
    }
}
