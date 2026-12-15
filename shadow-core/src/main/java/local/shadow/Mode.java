package local.shadow;

public enum Mode {
    OFF, VALUE, TIME, BOTH;

    public boolean valueEnabled() {
        return this == VALUE || this == BOTH;
    }

    public boolean timeEnabled() {
        return this == TIME || this == BOTH;
    }
}
