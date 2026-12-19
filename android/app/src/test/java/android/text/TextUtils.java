package android.text;

/** JVM fixture support for the Media3 parser's text check. */
public final class TextUtils {
    private TextUtils() {}

    public static boolean isEmpty(CharSequence value) {
        return value == null || value.length() == 0;
    }

    public static boolean equals(CharSequence first, CharSequence second) {
        return first == second || (first != null && second != null && first.toString().contentEquals(second));
    }
}
