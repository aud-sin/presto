package android.net;

import java.net.URI;

/** JVM fixture support for the hierarchical HTTPS references passed to the Media3 parser. */
public final class Uri implements Comparable<Uri> {
    public static final Uri EMPTY = new Uri("");
    private final String value;

    private Uri(String value) {
        this.value = value;
    }

    public static Uri parse(String value) {
        return new Uri(value);
    }

    public boolean isHierarchical() {
        return !parsed().isOpaque();
    }

    public String getScheme() {
        return parsed().getScheme();
    }

    public String getEncodedAuthority() {
        return parsed().getRawAuthority();
    }

    public String getEncodedUserInfo() {
        return parsed().getRawUserInfo();
    }

    public String getEncodedPath() {
        return parsed().getRawPath();
    }

    public String getEncodedQuery() {
        return parsed().getRawQuery();
    }

    public String getEncodedFragment() {
        return parsed().getRawFragment();
    }

    public int getPort() {
        return parsed().getPort();
    }

    private URI parsed() {
        return URI.create(value);
    }

    @Override
    public String toString() {
        return value;
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof Uri uri && value.equals(uri.value);
    }

    @Override
    public int hashCode() {
        return value.hashCode();
    }

    @Override
    public int compareTo(Uri other) {
        return value.compareTo(other.value);
    }
}
