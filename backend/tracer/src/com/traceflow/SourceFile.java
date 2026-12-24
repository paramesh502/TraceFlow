package com.traceflow;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Works out how to compile and launch the submitted code.
 *
 * @param fileName  name the source must be saved under (without .java)
 * @param mainClass class to launch, or null if none has a main method
 * @param source    code to compile; line numbers match what the user typed
 */
record SourceFile(String fileName, String mainClass, String source) {

    private static final Pattern PACKAGE = Pattern.compile("\\bpackage\\s+([\\w.]+)\\s*;");
    private static final Pattern IMPORT = Pattern.compile("\\bimport\\s+[\\w.\\s]+(?:\\*\\s*)?;");
    private static final Pattern TYPE = Pattern.compile(
            "(\\bpublic\\s+)?(?:\\b(?:final|abstract|sealed|strictfp)\\s+)*"
            + "\\b(?:class|interface|enum|record)\\s+(\\w+)");
    private static final Pattern MAIN = Pattern.compile(
            "\\bstatic\\b[^;{}()]*\\bvoid\\s+main\\s*\\(\\s*(?:final\\s+)?(?:java\\.lang\\.)?String\\b");

    static SourceFile of(String source) {
        String code = blankCommentsAndLiterals(source);
        String topLevel = keepDepth(code, 0);

        String publicType = null;
        String firstType = null;
        String mainType = null;
        Matcher type = TYPE.matcher(topLevel);
        while (type.find()) {
            String name = type.group(2);
            boolean isPublic = type.group(1) != null;
            if (firstType == null) firstType = name;
            if (isPublic) publicType = name;
            // If several classes have a main method, prefer the public one.
            if ((mainType == null || isPublic) && hasMain(code, type.end())) mainType = name;
        }
        if (firstType == null) return wrapSnippet(source, topLevel);

        Matcher pkg = PACKAGE.matcher(topLevel);
        String prefix = pkg.find() ? pkg.group(1) + "." : "";
        return new SourceFile(
                publicType != null ? publicType : firstType,
                mainType == null ? null : prefix + mainType,
                source);
    }

    /**
     * Statements without a class: wrap them in one. The wrapper goes on the first
     * line, so line numbers in the trace and in compiler errors stay correct.
     */
    private static SourceFile wrapSnippet(String source, String topLevel) {
        StringBuilder imports = new StringBuilder("import java.util.*; ");
        StringBuilder body = new StringBuilder(source);
        Matcher m = IMPORT.matcher(topLevel);
        while (m.find()) {
            imports.append(m.group().replaceAll("\\s+", " ")).append(' ');
            for (int i = m.start(); i < m.end(); i++) {
                if (body.charAt(i) != '\n') body.setCharAt(i, ' ');
            }
        }
        return new SourceFile("Main", "Main", imports
                + "public class Main { public static void main(String[] args) throws Exception { "
                + body + "\n}}\n");
    }

    private static boolean hasMain(String code, int from) {
        int open = code.indexOf('{', from);
        if (open < 0) return false;
        int depth = 0;
        int end = open;
        for (; end < code.length(); end++) {
            char c = code.charAt(end);
            if (c == '{') depth++;
            if (c == '}' && --depth == 0) break;
        }
        return MAIN.matcher(keepDepth(code.substring(open, end), 1)).find();
    }

    /** Blank out everything that isn't at the given brace depth, keeping positions. */
    private static String keepDepth(String code, int wanted) {
        StringBuilder out = new StringBuilder(code);
        int depth = 0;
        for (int i = 0; i < code.length(); i++) {
            char c = code.charAt(i);
            if (c == '}') depth--;
            if (depth != wanted && c != '\n' && c != '{' && c != '}') out.setCharAt(i, ' ');
            if (c == '{') depth++;
        }
        return out.toString();
    }

    /** Replace comments, strings and char literals with spaces, keeping positions. */
    static String blankCommentsAndLiterals(String source) {
        StringBuilder out = new StringBuilder(source);
        int i = 0;
        while (i < source.length()) {
            int end = i;
            if (source.startsWith("//", i)) {
                end = source.indexOf('\n', i);
                if (end < 0) end = source.length();
            } else if (source.startsWith("/*", i)) {
                end = source.indexOf("*/", i + 2);
                end = end < 0 ? source.length() : end + 2;
            } else if (source.startsWith("\"\"\"", i)) {
                end = endOfLiteral(source, i + 3, "\"\"\"");
            } else if (source.charAt(i) == '"' || source.charAt(i) == '\'') {
                end = endOfLiteral(source, i + 1, source.substring(i, i + 1));
            }
            if (end == i) {
                i++;
                continue;
            }
            for (; i < end; i++) {
                if (source.charAt(i) != '\n') out.setCharAt(i, ' ');
            }
        }
        return out.toString();
    }

    private static int endOfLiteral(String s, int from, String quote) {
        for (int i = from; i < s.length(); i++) {
            if (s.charAt(i) == '\\') {
                i++;
            } else if (s.startsWith(quote, i)) {
                return i + quote.length();
            } else if (s.charAt(i) == '\n' && quote.length() == 1) {
                return i; // unterminated: javac will report it
            }
        }
        return s.length();
    }
}
