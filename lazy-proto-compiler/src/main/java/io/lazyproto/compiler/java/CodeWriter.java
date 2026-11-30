package io.lazyproto.compiler.java;

/**
 * Lightweight, deterministic indented source-code builder.
 */
public final class CodeWriter {
    private final StringBuilder sb = new StringBuilder(8192);
    private int indent = 0;

    public CodeWriter indent() {
        indent++;
        return this;
    }

    public CodeWriter dedent() {
        if (indent > 0) indent--;
        return this;
    }

    public CodeWriter blankLine() {
        sb.append('\n');
        return this;
    }

    public CodeWriter line(String text) {
        if (!text.isEmpty()) {
            writeIndent();
            sb.append(text);
        }
        sb.append('\n');
        return this;
    }

    public CodeWriter linef(String fmt, Object... args) {
        return line(String.format(fmt, args));
    }

    public CodeWriter openBlock(String header) {
        line(header + " {");
        return indent();
    }

    public CodeWriter openBlockf(String fmt, Object... args) {
        return openBlock(String.format(fmt, args));
    }

    public CodeWriter closeBlock() {
        dedent();
        return line("}");
    }

    public CodeWriter closeBlock(String suffix) {
        dedent();
        return line("}" + suffix);
    }

    private void writeIndent() {
        for (int i = 0; i < indent; i++) {
            sb.append("    ");
        }
    }

    @Override
    public String toString() {
        return sb.toString();
    }
}
