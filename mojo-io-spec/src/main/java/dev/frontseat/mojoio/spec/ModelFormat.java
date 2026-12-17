package dev.frontseat.mojoio.spec;

/**
 * Constants of the model format, what {@code -b mojoio-describe} writes: a reactor's projects as Maven's
 * effective model and reactor order say them, and nothing a plugin says. See docs/model.md.
 */
public final class ModelFormat {

    public static final String FORMAT = "mojo-io-model";
    public static final int VERSION = 1;

    private ModelFormat() {}
}
