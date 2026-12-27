package com.seldomsolemn.disconnect;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.text.style.ReplacementSpan;
import android.view.View;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Formulas. Finds LaTeX-style maths in a reply ($…$, $$…$$, \(…\), \[…\]), and draws it: fractions,
 * roots, sub- and superscripts, sums and integrals with limits, tall brackets, matrices, cases.
 * Everything is drawn with the phone's own fonts on a Canvas; there is no web view and no library.
 * Code spans and code blocks are never touched, so a formula inside code stays as it was typed.
 */
final class Tex {
    private Tex() {}

    // =============================================================================================
    // finding the formulas in Markdown
    private static final char OPEN = '', CLOSE = '';

    /**
     * Replaces every formula outside code by a placeholder and returns the new text. {@code found}
     * receives the formulas as written, delimiters included, in the order of the placeholders.
     */
    static String extract(String md, List<String> found) {
        if (md.indexOf('$') < 0 && md.indexOf("\\(") < 0 && md.indexOf("\\[") < 0) return md;
        if (md.indexOf(OPEN) >= 0 || md.indexOf(CLOSE) >= 0) return md; // our own markers are taken: leave the text alone
        StringBuilder out = new StringBuilder(md.length());
        int n = md.length(), i = 0;
        boolean lineStart = true;
        while (i < n) {
            char ch = md.charAt(i);
            if (lineStart) {
                int fence = fenceAt(md, i);
                if (fence > 0) { // a fenced code block: copy it whole
                    int end = fenceEnd(md, i, fence);
                    out.append(md, i, end);
                    i = end;
                    continue;
                }
            }
            if (ch == '`') { // inline code: copy up to the matching run of backticks
                int run = 1;
                while (i + run < n && md.charAt(i + run) == '`') run++;
                int close = closingTicks(md, i + run, run);
                int end = close < 0 ? i + run : close + run;
                out.append(md, i, end);
                i = end;
                lineStart = false;
                continue;
            }
            if (ch == '\\' && i + 1 < n && (md.charAt(i + 1) == '\\' || md.charAt(i + 1) == '$')) { // an escaped \ or $
                out.append(ch).append(md.charAt(i + 1));
                i += 2;
                lineStart = false;
                continue;
            }
            int end = -1;
            if (ch == '$') {
                if (i + 1 < n && md.charAt(i + 1) == '$') end = closeOf(md, i + 2, "$$", true);
                else end = inlineDollar(md, i);
            } else if (ch == '\\' && i + 1 < n && md.charAt(i + 1) == '[') {
                end = closeOf(md, i + 2, "\\]", true);
            } else if (ch == '\\' && i + 1 < n && md.charAt(i + 1) == '(') {
                end = closeOf(md, i + 2, "\\)", true);
            }
            if (end > 0) {
                out.append(OPEN).append(found.size()).append(CLOSE);
                found.add(md.substring(i, end));
                i = end;
                lineStart = false;
                continue;
            }
            out.append(ch);
            if (ch == '\n') lineStart = true;
            else if (ch != ' ' && ch != '\t') lineStart = false;
            i++;
        }
        return out.toString();
    }

    /** Puts the formulas back as they were written (for text that is shown as it is). */
    static String restore(String text, List<String> found) {
        if (text.indexOf(OPEN) < 0) return text;
        StringBuilder out = new StringBuilder();
        int i = 0;
        while (i < text.length()) {
            int open = text.indexOf(OPEN, i);
            int close = open < 0 ? -1 : text.indexOf(CLOSE, open);
            if (open < 0 || close < 0) break;
            out.append(text, i, open);
            int index = index(text, open, close);
            out.append(index >= 0 && index < found.size() ? found.get(index) : "");
            i = close + 1;
        }
        return out.append(text, i, text.length()).toString();
    }

    /** The placeholder number between {@code open} and {@code close}, or -1. */
    static int index(String text, int open, int close) {
        try {
            return Integer.parseInt(text.substring(open + 1, close));
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    static int nextPlaceholder(String text, int from) {
        return text.indexOf(OPEN, from);
    }

    static int placeholderEnd(String text, int open) {
        return text.indexOf(CLOSE, open);
    }

    static boolean isDisplay(String written) {
        return written.startsWith("$$") || written.startsWith("\\[");
    }

    /** The formula without its delimiters. */
    static String body(String written) {
        int cut = written.startsWith("$$") || written.startsWith("\\[") || written.startsWith("\\(") ? 2 : 1;
        return written.length() >= 2 * cut ? written.substring(cut, written.length() - cut) : "";
    }

    private static int fenceAt(String md, int i) {
        int n = md.length(), j = i;
        while (j < n && md.charAt(j) == ' ' && j - i < 3) j++;
        if (j >= n) return 0;
        char mark = md.charAt(j);
        if (mark != '`' && mark != '~') return 0;
        int run = 0;
        while (j + run < n && md.charAt(j + run) == mark) run++;
        return run < 3 ? 0 : mark == '`' ? run : run * 1000; // a tilde fence is told apart by the factor
    }

    private static int fenceEnd(String md, int start, int fence) {
        char mark = fence >= 1000 ? '~' : '`';
        int run = fence >= 1000 ? fence / 1000 : fence;
        int n = md.length();
        int line = md.indexOf('\n', start);
        while (line >= 0 && line + 1 < n) {
            int j = line + 1;
            while (j < n && md.charAt(j) == ' ') j++;
            int count = 0;
            while (j + count < n && md.charAt(j + count) == mark) count++;
            if (count >= run) {
                int eol = md.indexOf('\n', j + count);
                String rest = md.substring(j + count, eol < 0 ? n : eol);
                if (rest.trim().isEmpty()) return eol < 0 ? n : eol + 1;
            }
            line = md.indexOf('\n', line + 1);
        }
        return n; // not closed yet: everything after it is code
    }

    private static int closingTicks(String md, int from, int run) {
        int n = md.length(), i = from;
        while (i < n) {
            if (md.charAt(i) != '`') {
                i++;
                continue;
            }
            int count = 0;
            while (i + count < n && md.charAt(i + count) == '`') count++;
            if (count == run) return i;
            i += count;
        }
        return -1;
    }

    /** The index just after {@code closer}, looking from {@code from}; -1 when it is not there. */
    private static int closeOf(String md, int from, String closer, boolean manyLines) {
        int n = md.length();
        for (int i = from; i < n; i++) {
            char ch = md.charAt(i);
            if (ch == '\n') {
                if (!manyLines) return -1;
                int j = i + 1;
                while (j < n && (md.charAt(j) == ' ' || md.charAt(j) == '\t')) j++;
                if (j < n && md.charAt(j) == '\n') return -1; // a blank line ends it
            }
            if (ch == '`') return -1;
            if (md.startsWith(closer, i)) {
                if (md.substring(from, i).trim().isEmpty()) return -1;
                return i + closer.length();
            }
            if (ch == '\\') i++; // \\ and \$ are not the end
        }
        return -1;
    }

    /** $…$ on one line. Strict enough that prices ("$5 and $10") are left alone. */
    private static int inlineDollar(String md, int open) {
        int n = md.length();
        if (open + 1 >= n) return -1;
        char first = md.charAt(open + 1);
        if (first == ' ' || first == '\t' || first == '\n' || first == '$') return -1;
        if (open > 0 && (Character.isLetterOrDigit(md.charAt(open - 1)) || md.charAt(open - 1) == '$')) return -1;
        for (int i = open + 1; i < n && i - open < 600; i++) {
            char ch = md.charAt(i);
            if (ch == '\n' || ch == '`') return -1;
            if (ch == '\\') {
                i++;
                continue;
            }
            if (ch != '$') continue;
            char before = md.charAt(i - 1);
            if (before == ' ' || before == '\t') return -1;
            if (i + 1 < n && Character.isDigit(md.charAt(i + 1))) return -1;
            return i + 1;
        }
        return -1;
    }

    // =============================================================================================
    // boxes: what a laid-out formula is made of. y grows downwards; (x, y) is the left end of the baseline.
    abstract static class Box {
        float w, up, down;

        abstract void draw(Canvas c, float x, float y, Paint p);
    }

    private static final class Glyph extends Box {
        final String s;
        final float size;
        final Typeface face;

        Glyph(String s, float size, Typeface face, Paint p) {
            this.s = s;
            this.size = size;
            this.face = face;
            p.setTextSize(size);
            p.setTypeface(face);
            w = p.measureText(s);
            Rect r = new Rect();
            p.getTextBounds(s, 0, s.length(), r);
            if (!r.isEmpty()) {
                up = -r.top;
                down = r.bottom;
                if (face.isItalic()) w = Math.max(w, r.right + 0.04f * size); // a slanted f or j leans past its own width
            }
        }

        @Override
        void draw(Canvas c, float x, float y, Paint p) {
            p.setStyle(Paint.Style.FILL);
            p.setTextSize(size);
            p.setTypeface(face);
            c.drawText(s, x, y, p);
        }
    }

    /** A filled rectangle from {@code up} above the baseline to {@code down} below it. */
    private static final class Rule extends Box {
        @Override
        void draw(Canvas c, float x, float y, Paint p) {
            p.setStyle(Paint.Style.FILL);
            c.drawRect(x, y - up, x + w, y + down, p);
        }
    }

    private static final class Stroke extends Box {
        final Path path = new Path();
        float thick;

        @Override
        void draw(Canvas c, float x, float y, Paint p) {
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(thick);
            p.setStrokeJoin(Paint.Join.ROUND);
            p.setStrokeCap(Paint.Cap.ROUND);
            c.save();
            c.translate(x, y);
            c.drawPath(path, p);
            c.restore();
            p.setStyle(Paint.Style.FILL);
        }
    }

    private static final class Group extends Box {
        private final List<Box> kids = new ArrayList<>();
        private final List<float[]> at = new ArrayList<>();

        /** Places {@code b} with its baseline start at (dx, dy) and grows this box around it. */
        void add(Box b, float dx, float dy) {
            kids.add(b);
            at.add(new float[]{dx, dy});
            w = Math.max(w, dx + b.w);
            up = Math.max(up, b.up - dy);
            down = Math.max(down, b.down + dy);
        }

        @Override
        void draw(Canvas c, float x, float y, Paint p) {
            for (int i = 0; i < kids.size(); i++) kids.get(i).draw(c, x + at.get(i)[0], y + at.get(i)[1], p);
        }
    }

    private static Box space(float width) {
        Group g = new Group();
        g.w = width;
        return g;
    }

    // =============================================================================================
    // the formula as a tree
    private static final int ROW = 0, SYM = 1, FRAC = 2, SQRT = 3, SCRIPT = 4, DELIM = 5, TEXT = 6, ACCENT = 7, GRID = 8,
            SPACE = 9, BOXED = 10;
    private static final int ORD = 0, BIN = 1, REL = 2, PUNCT = 3, LEFT = 4, RIGHT = 5, BIG = 6, FUNC = 7;

    private static final class Node {
        final int kind;
        String s = "", left = "", right = "";
        int cls = ORD;
        boolean italic, bold, limits, integral, noRule;
        Node a, b, c;
        final List<Node> list = new ArrayList<>();
        final List<List<Node>> rows = new ArrayList<>();
        float em;

        Node(int kind) {
            this.kind = kind;
        }
    }

    private static final Map<String, String[]> SYMBOLS = new HashMap<>();
    private static final Map<String, Float> SPACES = new HashMap<>();
    private static final String FUNCTIONS = " sin cos tan cot sec csc arcsin arccos arctan sinh cosh tanh coth log ln lg exp deg dim ker hom arg ";
    private static final String LIMIT_FUNCTIONS = " lim limsup liminf max min sup inf det gcd Pr argmax argmin ";

    private static void symbols(String cls, String pairs) {
        String[] parts = pairs.trim().split("\\s+");
        for (int i = 0; i + 1 < parts.length; i += 2) SYMBOLS.put(parts[i], new String[]{parts[i + 1], cls});
    }

    static {
        symbols("i", "alpha α beta β gamma γ delta δ epsilon ϵ varepsilon ε zeta ζ eta η theta θ vartheta ϑ iota ι kappa κ "
                + "lambda λ mu μ nu ν xi ξ pi π varpi ϖ rho ρ varrho ϱ sigma σ varsigma ς tau τ upsilon υ phi ϕ varphi φ chi χ "
                + "psi ψ omega ω");
        symbols("o", "Gamma Γ Delta Δ Theta Θ Lambda Λ Xi Ξ Pi Π Sigma Σ Upsilon Υ Phi Φ Psi Ψ Omega Ω infty ∞ partial ∂ "
                + "nabla ∇ forall ∀ exists ∃ nexists ∄ emptyset ∅ varnothing ∅ hbar ℏ ell ℓ Re ℜ Im ℑ aleph ℵ angle ∠ "
                + "triangle △ square □ ldots … cdots ⋯ vdots ⋮ ddots ⋱ dots … dotsc … dotsb ⋯ prime ′ degree ° neg ¬ lnot ¬ "
                + "top ⊤ bot ⊥ backslash \\ checkmark ✓ dagger † therefore ∴ because ∵ sharp ♯ flat ♭ pounds £ S § "
                + "vert | Vert ‖ lvert | rvert | lVert ‖ rVert ‖ imath ı jmath ȷ complement ∁ Box □ diamond ⋄ QED ∎ qed ∎");
        symbols("b", "times × div ÷ cdot ⋅ pm ± mp ∓ ast ∗ star ⋆ circ ∘ bullet ∙ oplus ⊕ ominus ⊖ otimes ⊗ odot ⊙ cup ∪ cap ∩ "
                + "setminus ∖ land ∧ wedge ∧ lor ∨ vee ∨ sqcup ⊔ sqcap ⊓ uplus ⊎ amalg ⨿ bmod mod");
        symbols("r", "leq ≤ le ≤ geq ≥ ge ≥ neq ≠ ne ≠ approx ≈ equiv ≡ sim ∼ simeq ≃ cong ≅ propto ∝ ll ≪ gg ≫ in ∈ notin ∉ "
                + "ni ∋ subset ⊂ supset ⊃ subseteq ⊆ supseteq ⊇ nsubseteq ⊈ perp ⊥ parallel ∥ mid ∣ nmid ∤ to → rightarrow → "
                + "leftarrow ← gets ← leftrightarrow ↔ Rightarrow ⇒ Leftarrow ⇐ Leftrightarrow ⇔ implies ⟹ impliedby ⟸ iff ⟺ "
                + "mapsto ↦ longrightarrow ⟶ longleftarrow ⟵ Longrightarrow ⟹ uparrow ↑ downarrow ↓ updownarrow ↕ nearrow ↗ "
                + "searrow ↘ hookrightarrow ↪ rightharpoonup ⇀ rightleftharpoons ⇌ vdash ⊢ dashv ⊣ models ⊨ doteq ≐ "
                + "triangleq ≜ coloneqq ≔ lesssim ≲ gtrsim ≳ prec ≺ succ ≻ preceq ⪯ succeq ⪰ asymp ≍ leqslant ⩽ geqslant ⩾ "
                + "colon : nleq ≰ ngeq ≱ nsim ≁ ncong ≇ sqsubseteq ⊑ sqsupseteq ⊒ lt < gt >");
        symbols("L", "sum ∑ prod ∏ coprod ∐ bigcup ⋃ bigcap ⋂ bigoplus ⨁ bigotimes ⨂ bigvee ⋁ bigwedge ⋀ bigsqcup ⨆ biguplus ⨄");
        symbols("I", "int ∫ iint ∬ iiint ∭ oint ∮");
        symbols("O", "langle ⟨ lfloor ⌊ lceil ⌈ lbrace { lbrack [ lparen (");
        symbols("C", "rangle ⟩ rfloor ⌋ rceil ⌉ rbrace } rbrack ] rparen )");
        String[][] spaces = {{",", "0.167"}, {":", "0.222"}, {">", "0.222"}, {";", "0.278"}, {"!", "-0.167"}, {" ", "0.33"},
                {"quad", "1"}, {"qquad", "2"}, {"enspace", "0.5"}, {"thinspace", "0.167"}, {"medspace", "0.222"},
                {"thickspace", "0.278"}, {"negthinspace", "-0.167"}, {"hfill", "1"}, {"space", "0.33"}, {"nobreakspace", "0.33"}};
        for (String[] s : spaces) SPACES.put(s[0], Float.parseFloat(s[1]));
    }

    // ---- reading LaTeX --------------------------------------------------------------------------
    private static final class Reader {
        private static final int TO_BRACE = 1, TO_RIGHT = 2, TO_CELL = 4;
        final String src;
        final Paint probe;
        int i;
        boolean bold, upright;
        int alphabet; // 0 plain, 1 blackboard, 2 script
        private int depth;
        private static final int MAX_DEPTH = 60;

        Reader(String src, Paint probe) {
            this.src = src;
            this.probe = probe;
        }

        private void blanks() {
            while (i < src.length() && Character.isWhitespace(src.charAt(i))) i++;
        }

        /** The command name at i (which is a backslash), without consuming it. */
        private String command() {
            int j = i + 1;
            if (j >= src.length()) return "";
            if (!Character.isLetter(src.charAt(j))) return src.substring(j, j + 1);
            while (j < src.length() && Character.isLetter(src.charAt(j)) && src.charAt(j) < 128) j++;
            return src.substring(i + 1, j);
        }

        private void skipCommand(String name) {
            i += 1 + name.length();
        }

        Node row(int stop) {
            if (++depth > MAX_DEPTH) throw new IllegalStateException("nested too deep"); // shown as text instead
            try {
                return rowInside(stop);
            } finally {
                depth--;
            }
        }

        private Node rowInside(int stop) {
            Node row = new Node(ROW);
            while (true) {
                blanks();
                if (i >= src.length()) break;
                char ch = src.charAt(i);
                if (ch == '}') {
                    if ((stop & TO_BRACE) != 0) break;
                    i++;
                    continue;
                }
                if (ch == '&') {
                    if ((stop & TO_CELL) != 0) break;
                    i++;
                    continue;
                }
                if (ch == '\\') {
                    String name = command();
                    if (name.equals("right") && (stop & TO_RIGHT) != 0) break;
                    if ((stop & TO_CELL) != 0 && (name.equals("\\") || name.equals("end") || name.equals("cr"))) break;
                    if (name.equals("\\") || name.equals("cr") || name.equals("newline")) { // a line break outside a table
                        skipCommand(name);
                        Node gap = new Node(SPACE);
                        gap.em = 1;
                        row.list.add(gap);
                        continue;
                    }
                }
                Node atom = ch == '^' || ch == '_' || ch == '\'' ? new Node(ROW) : atom();
                if (atom == null) continue;
                row.list.add(scripts(atom));
            }
            return row;
        }

        private Node scripts(Node base) {
            Node sub = null, sup = null;
            while (true) {
                blanks();
                if (i >= src.length()) break;
                char ch = src.charAt(i);
                if (ch == '^') {
                    i++;
                    Node more = arg();
                    sup = sup == null ? more : pair(sup, more);
                } else if (ch == '_') {
                    i++;
                    Node more = arg();
                    sub = sub == null ? more : pair(sub, more);
                } else if (ch == '\'') {
                    StringBuilder primes = new StringBuilder();
                    while (i < src.length() && src.charAt(i) == '\'') {
                        primes.append('′');
                        i++;
                    }
                    Node mark = symbol(primes.toString(), ORD, false);
                    sup = sup == null ? mark : pair(sup, mark);
                } else if (ch == '\\' && (command().equals("limits") || command().equals("nolimits"))) {
                    base.limits = command().equals("limits");
                    skipCommand(command());
                } else {
                    break;
                }
            }
            if (sub == null && sup == null) return base;
            Node node = new Node(SCRIPT);
            node.a = base;
            node.b = sub;
            node.c = sup;
            return node;
        }

        private static Node pair(Node first, Node second) {
            Node row = new Node(ROW);
            row.list.add(first);
            row.list.add(second);
            return row;
        }

        /** What follows ^ or _ or a command: a {group}, a command, or one character. */
        private Node arg() {
            blanks();
            if (i >= src.length()) return new Node(ROW);
            char ch = src.charAt(i);
            if (ch == '{') return group();
            if (ch == '\\') {
                if (++depth > MAX_DEPTH) throw new IllegalStateException("nested too deep");
                try {
                    Node atom = atom();
                    return atom == null ? new Node(ROW) : atom;
                } finally {
                    depth--;
                }
            }
            i++;
            return character(ch, false);
        }

        private Node group() {
            i++; // {
            Node row = row(TO_BRACE);
            if (i < src.length() && src.charAt(i) == '}') i++;
            return row;
        }

        /** The text of a {group} as written, for \text and friends. */
        private String raw() {
            blanks();
            if (i >= src.length()) return "";
            if (src.charAt(i) != '{') return String.valueOf(src.charAt(i++));
            int depth = 0, start = i + 1;
            for (; i < src.length(); i++) {
                char ch = src.charAt(i);
                if (ch == '\\') i++;
                else if (ch == '{') depth++;
                else if (ch == '}' && --depth == 0) break;
            }
            String inside = src.substring(start, Math.min(i, src.length()));
            if (i < src.length()) i++;
            return inside.replace("\\ ", " ").replace("\\_", "_").replace("\\%", "%").replace("\\&", "&")
                    .replace("\\$", "$").replace("\\#", "#").replace("\\{", "{").replace("\\}", "}").replace("~", " ");
        }

        private Node symbol(String s, int cls, boolean italic) {
            Node n = new Node(SYM);
            n.s = s;
            n.cls = cls;
            n.italic = italic && !upright;
            n.bold = bold;
            return n;
        }

        private Node text(String s) {
            Node n = new Node(TEXT);
            n.s = s;
            n.bold = bold;
            return n;
        }

        private Node character(char ch, boolean wholeNumber) {
            if (Character.isDigit(ch)) {
                StringBuilder digits = new StringBuilder().append(ch);
                while (wholeNumber && i < src.length() && (Character.isDigit(src.charAt(i))
                        || src.charAt(i) == '.' && i + 1 < src.length() && Character.isDigit(src.charAt(i + 1)))) {
                    digits.append(src.charAt(i++));
                }
                return symbol(digits.toString(), ORD, false);
            }
            if (Character.isLetter(ch)) return symbol(letter(ch), ORD, alphabet == 0);
            switch (ch) {
                case '+': return symbol("+", BIN, false);
                case '-': return symbol("−", BIN, false);
                case '*': return symbol("∗", BIN, false);
                case '=': case '<': case '>': case ':': return symbol(String.valueOf(ch), REL, false);
                case ',': case ';': return symbol(String.valueOf(ch), PUNCT, false);
                case '(': case '[': return symbol(String.valueOf(ch), LEFT, false);
                case ')': case ']': return symbol(String.valueOf(ch), RIGHT, false);
                case '~': {
                    Node gap = new Node(SPACE);
                    gap.em = 0.33f;
                    return gap;
                }
                default: return symbol(String.valueOf(ch), ORD, false);
            }
        }

        /** A letter in the current alphabet (\mathbb, \mathcal), when the phone's fonts have it. */
        private String letter(char ch) {
            if (alphabet == 0 || ch > 'z') return String.valueOf(ch);
            String mapped = null;
            if (alphabet == 1 && ch >= 'A' && ch <= 'Z') {
                int at = "CHNPQRZ".indexOf(ch);
                mapped = at >= 0 ? String.valueOf("ℂℍℕℙℚℝℤ".charAt(at)) : new String(Character.toChars(0x1D538 + ch - 'A'));
            } else if (alphabet == 2 && ch >= 'A' && ch <= 'Z') {
                int at = "BEFHILMR".indexOf(ch);
                mapped = at >= 0 ? String.valueOf("ℬℰℱℋℐℒℳℛ".charAt(at)) : new String(Character.toChars(0x1D49C + ch - 'A'));
            }
            return mapped != null && probe.hasGlyph(mapped) ? mapped : String.valueOf(ch);
        }

        private String delimiter() {
            blanks();
            if (i >= src.length()) return "";
            char ch = src.charAt(i);
            if (ch != '\\') {
                i++;
                return ch == '.' ? "" : ch == '<' ? "⟨" : ch == '>' ? "⟩" : String.valueOf(ch);
            }
            String name = command();
            skipCommand(name);
            switch (name) {
                case "{": case "lbrace": return "{";
                case "}": case "rbrace": return "}";
                case "|": case "Vert": case "lVert": case "rVert": return "‖";
                case "vert": case "lvert": case "rvert": return "|";
                case "langle": return "⟨";
                case "rangle": return "⟩";
                case "lfloor": return "⌊";
                case "rfloor": return "⌋";
                case "lceil": return "⌈";
                case "rceil": return "⌉";
                default: return "";
            }
        }

        private Node styled(boolean makeBold, boolean makeUpright, int useAlphabet) {
            boolean b = bold, u = upright;
            int a = alphabet;
            bold = bold || makeBold;
            upright = upright || makeUpright;
            if (useAlphabet > 0) alphabet = useAlphabet;
            Node inside = arg();
            bold = b;
            upright = u;
            alphabet = a;
            return inside;
        }

        private Node atom() {
            char ch = src.charAt(i);
            if (ch == '{') return group();
            if (ch != '\\') {
                i++;
                return character(ch, true);
            }
            String name = command();
            skipCommand(name);
            if (name.isEmpty()) return null;
            Float gap = SPACES.get(name);
            if (gap != null) {
                Node n = new Node(SPACE);
                n.em = gap;
                return n;
            }
            String[] known = SYMBOLS.get(name);
            if (known != null) {
                switch (known[1]) {
                    case "i": return symbol(known[0], ORD, true);
                    case "b": return name.equals("bmod") ? func(" mod ", false) : symbol(known[0], BIN, false);
                    case "r": return symbol(known[0], REL, false);
                    case "O": return symbol(known[0], LEFT, false);
                    case "C": return symbol(known[0], RIGHT, false);
                    case "L": case "I": {
                        Node n = symbol(known[0], BIG, false);
                        n.limits = known[1].equals("L");
                        n.integral = !n.limits;
                        return n;
                    }
                    default: return symbol(known[0], ORD, false);
                }
            }
            if (FUNCTIONS.contains(" " + name + " ")) return func(name, false);
            if (LIMIT_FUNCTIONS.contains(" " + name + " ")) return func(name.startsWith("arg") ? "arg " + name.substring(3) : name, true);
            switch (name) {
                case "frac": case "dfrac": case "tfrac": case "cfrac": case "binom": case "dbinom": case "tbinom": {
                    Node n = new Node(FRAC);
                    n.a = arg();
                    n.b = arg();
                    if (name.endsWith("binom")) {
                        n.noRule = true;
                        Node wrap = new Node(DELIM);
                        wrap.left = "(";
                        wrap.right = ")";
                        wrap.a = n;
                        return wrap;
                    }
                    return n;
                }
                case "sqrt": {
                    Node n = new Node(SQRT);
                    blanks();
                    if (i < src.length() && src.charAt(i) == '[') {
                        int close = src.indexOf(']', i);
                        if (close > 0) {
                            n.b = new Reader(src.substring(i + 1, close), probe).row(0);
                            i = close + 1;
                        }
                    }
                    n.a = arg();
                    return n;
                }
                case "left": {
                    Node n = new Node(DELIM);
                    n.left = delimiter();
                    n.a = row(TO_RIGHT);
                    blanks();
                    if (i < src.length() && src.charAt(i) == '\\' && command().equals("right")) {
                        skipCommand("right");
                        n.right = delimiter();
                    }
                    return n;
                }
                case "right": case "middle": {
                    String mark = delimiter(); // a stray one: show the plain character
                    return mark.isEmpty() ? null : symbol(mark, ORD, false);
                }
                case "begin": return environment(raw().trim());
                case "end":
                    raw();
                    return null;
                case "text": case "textrm": case "textnormal": case "mbox": case "hbox": case "textit": case "textsf": case "texttt":
                    return text(raw());
                case "textbf": {
                    Node n = text(raw());
                    n.bold = true;
                    return n;
                }
                case "operatorname": {
                    boolean star = i < src.length() && src.charAt(i) == '*';
                    if (star) i++;
                    return func(raw().trim(), star);
                }
                case "mathrm": case "mathsf": case "mathtt": case "mathit": case "mathnormal": case "rm":
                    return styled(false, !name.equals("mathit") && !name.equals("mathnormal"), 0);
                case "mathbf": case "boldsymbol": case "bm": case "bf": case "pmb": return styled(true, name.equals("mathbf"), 0);
                case "mathbb": case "Bbb": return styled(false, true, 1);
                case "mathcal": case "mathscr": case "cal": return styled(false, true, 2);
                case "hat": case "widehat": case "bar": case "overline": case "vec": case "overrightarrow": case "tilde":
                case "widetilde": case "dot": case "ddot": case "underline": case "check": case "breve": {
                    Node n = new Node(ACCENT);
                    n.s = name.startsWith("wide") ? name.substring(4) : name.equals("overrightarrow") ? "vec" : name;
                    n.a = arg();
                    return n;
                }
                case "boxed": case "fbox": {
                    Node n = new Node(BOXED);
                    n.a = arg();
                    return n;
                }
                case "not": {
                    Node next = arg();
                    if (next.kind == SYM) next.s = next.s + "̸";
                    return next;
                }
                case "pmod": {
                    Node row = new Node(ROW);
                    Node lead = new Node(SPACE);
                    lead.em = 0.6f;
                    row.list.add(lead);
                    row.list.add(symbol("(", LEFT, false));
                    row.list.add(func("mod ", false));
                    row.list.add(arg());
                    row.list.add(symbol(")", RIGHT, false));
                    return row;
                }
                case "tag": {
                    Node row = new Node(ROW);
                    Node lead = new Node(SPACE);
                    lead.em = 2;
                    row.list.add(lead);
                    row.list.add(text("(" + raw() + ")"));
                    return row;
                }
                case "substack": return new Reader(raw(), probe).table("substack");
                case "overbrace": case "underbrace": case "overset": case "underset": case "stackrel": case "xrightarrow": {
                    if (name.equals("overbrace") || name.equals("underbrace")) return arg();
                    Node first = arg();
                    Node base = name.equals("xrightarrow") ? symbol("⟶", REL, false) : arg();
                    Node n = new Node(SCRIPT);
                    base.limits = true;
                    n.a = base;
                    if (name.equals("underset")) n.b = first;
                    else n.c = first;
                    return n;
                }
                case "color": case "label": case "vspace": case "hspace": case "phantom": case "vphantom": case "hphantom":
                case "rule": case "kern": case "mkern": case "mskip": case "hskip":
                    raw();
                    return null;
                case "textcolor": case "colorbox":
                    raw();
                    return arg();
                case "displaystyle": case "textstyle": case "scriptstyle": case "scriptscriptstyle": case "limits":
                case "nolimits": case "nonumber": case "notag": case "hline": case "big": case "Big": case "bigg": case "Bigg":
                case "bigl": case "bigr": case "Bigl": case "Bigr": case "biggl": case "biggr": case "Biggl": case "Biggr":
                case "bigm": case "Bigm": case "allowbreak": case "relax": case "normalsize": case "small": case "large":
                case "mathstrut": case "strut": case "centering": case "itshape": case "it":
                    return null;
                case "{": return symbol("{", LEFT, false);
                case "}": return symbol("}", RIGHT, false);
                case "|": return symbol("‖", ORD, false);
                case "%": case "$": case "#": case "&": case "_": return symbol(name, ORD, false);
                default: return text("\\" + name); // unknown: show it rather than lose it
            }
        }

        private Node func(String name, boolean limits) {
            Node n = new Node(SYM);
            n.s = name;
            n.cls = FUNC;
            n.limits = limits;
            n.bold = bold;
            return n;
        }

        private Node environment(String name) {
            String env = name.endsWith("*") ? name.substring(0, name.length() - 1) : name;
            if (env.equals("array") || env.equals("alignedat") || env.equals("alignat") || env.equals("tabular")) {
                blanks();
                if (i < src.length() && src.charAt(i) == '{') raw();
            }
            return table(env);
        }

        /** Rows of cells up to \end{…} (or the end of the text): matrices, cases, aligned equations. */
        Node table(String env) {
            Node grid = new Node(GRID);
            grid.s = env;
            List<Node> line = new ArrayList<>();
            while (true) {
                line.add(row(TO_CELL));
                blanks();
                if (i >= src.length()) break;
                char ch = src.charAt(i);
                if (ch == '&') {
                    i++;
                    continue;
                }
                if (ch == '}') { // stray
                    i++;
                    continue;
                }
                String name = command();
                skipCommand(name);
                if (name.equals("end")) {
                    raw();
                    break;
                }
                grid.rows.add(line); // \\ or \cr
                line = new ArrayList<>();
                blanks();
                if (i < src.length() && src.charAt(i) == '[') { // \\[2ex]
                    int close = src.indexOf(']', i);
                    if (close > 0 && close - i < 12) i = close + 1;
                }
            }
            boolean empty = line.size() == 1 && line.get(0).list.isEmpty();
            if (!empty || grid.rows.isEmpty()) grid.rows.add(line);
            switch (env) {
                case "pmatrix": grid.left = "("; grid.right = ")"; break;
                case "bmatrix": grid.left = "["; grid.right = "]"; break;
                case "Bmatrix": grid.left = "{"; grid.right = "}"; break;
                case "vmatrix": grid.left = "|"; grid.right = "|"; break;
                case "Vmatrix": grid.left = "‖"; grid.right = "‖"; break;
                case "cases": case "dcases": case "rcases": grid.left = "{"; break;
                default: break;
            }
            return grid;
        }
    }

    // =============================================================================================
    // laying the tree out
    private static final class Layout {
        final Paint p;
        final float base;
        final Typeface roman = Typeface.create(Typeface.SERIF, Typeface.NORMAL), italic = Typeface.create(Typeface.SERIF, Typeface.ITALIC),
                bold = Typeface.create(Typeface.SERIF, Typeface.BOLD), boldItalic = Typeface.create(Typeface.SERIF, Typeface.BOLD_ITALIC);

        Layout(Paint p, float base) {
            this.p = p;
            this.base = base;
        }

        float size(int level) {
            return base * (level <= 1 ? 1f : level == 2 ? 0.72f : 0.58f);
        }

        /** How far above the baseline the fraction bar and the centre of + and = sit. */
        float axis(float size) {
            return 0.26f * size;
        }

        float rule(float size) {
            return Math.max(1.2f, 0.052f * size);
        }

        Typeface face(boolean it, boolean bd) {
            return bd ? (it ? boldItalic : bold) : it ? italic : roman;
        }

        Box lay(Node n, int level) {
            if (n == null) return space(0);
            switch (n.kind) {
                case ROW: return row(n, level);
                case SYM: return sym(n, level);
                case TEXT: return new Glyph(n.s, size(level), face(false, n.bold), p);
                case SPACE: return space(n.em * size(level));
                case FRAC: return frac(n, level);
                case SQRT: return sqrt(n, level);
                case SCRIPT: return script(n, level);
                case DELIM: return fenced(lay(n.a, level), n.left, n.right, level);
                case ACCENT: return accent(n, level);
                case GRID: return grid(n, level);
                case BOXED: return boxed(n, level);
                default: return space(0);
            }
        }

        private Box sym(Node n, int level) {
            float size = size(level);
            if (n.cls == BIG) {
                Glyph g = new Glyph(n.s, size * (level == 0 ? (n.integral ? 1.9f : 1.5f) : 1.05f), roman, p);
                Group centred = new Group();
                centred.add(g, 0, (g.up - g.down) / 2 - axis(size));
                return centred;
            }
            return new Glyph(n.s, size, face(n.italic, n.bold), p);
        }

        private static int cls(Node n) {
            if (n.kind == SYM) return n.cls;
            if (n.kind == SCRIPT && n.a != null) return cls(n.a);
            if (n.kind == SPACE) return -1;
            return ORD;
        }

        private Box row(Node n, int level) {
            Group g = new Group();
            float x = 0, size = size(level);
            int before = -2; // nothing yet
            for (int k = 0; k < n.list.size(); k++) {
                Node kid = n.list.get(k);
                int now = cls(kid);
                if (now == BIN && (before == -2 || before == BIN || before == REL || before == LEFT || before == PUNCT || before == BIG)) {
                    now = ORD; // a sign, not an operation: −x
                }
                if (before >= 0 && now >= 0) x += gap(before, now, level) * size;
                Box box = lay(kid, level);
                g.add(box, x, 0);
                x += box.w;
                if (now >= 0) before = now;
            }
            g.w = Math.max(g.w, x);
            return g;
        }

        private static float gap(int a, int b, int level) {
            boolean small = level >= 2;
            if (a == BIN || b == BIN) return small ? 0.05f : 0.222f;
            if (a == REL && b == REL) return 0;
            if (a == REL || b == REL) return small ? 0.08f : 0.278f;
            if (a == PUNCT) return small ? 0.05f : 0.167f;
            if ((b == BIG || b == FUNC) && (a == ORD || a == RIGHT || a == BIG || a == FUNC)) return 0.167f;
            if ((a == BIG || a == FUNC) && b == ORD) return 0.167f;
            return 0;
        }

        private Box frac(Node n, int level) {
            float size = size(level), t = n.noRule ? 0 : rule(size), axis = axis(size);
            int inner = level == 0 ? 1 : Math.min(3, level + 1);
            Box num = lay(n.a, inner), den = lay(n.b, inner);
            float gap = (level == 0 ? 0.2f : 0.13f) * size, pad = 0.12f * size;
            float width = Math.max(num.w, den.w) + 2 * pad;
            Group g = new Group();
            float left = pad * 0.4f;
            g.add(num, left + (width - num.w) / 2, -(axis + t / 2 + gap + num.down));
            g.add(den, left + (width - den.w) / 2, -axis + t / 2 + gap + den.up);
            if (t > 0) {
                Rule bar = new Rule();
                bar.w = width;
                bar.up = axis + t / 2;
                bar.down = -(axis - t / 2);
                g.add(bar, left, 0);
            }
            g.w = left + width + pad * 0.4f;
            return g;
        }

        private Box sqrt(Node n, int level) {
            float size = size(level), t = rule(size);
            Box body = lay(n.a, level);
            float gap = (level <= 1 ? 0.16f : 0.1f) * size;
            float top = Math.max(body.up, 0.45f * size) + gap + t, bottom = Math.max(body.down, 0.02f * size);
            float height = top + bottom, sign = Math.min(0.75f * size, 0.42f * size + 0.06f * height);
            Box index = n.b == null ? null : lay(n.b, 3);
            float shift = index == null ? 0 : Math.max(0, index.w - sign * 0.45f);
            Stroke mark = new Stroke();
            mark.thick = t;
            float y0 = bottom - height * 0.42f;
            mark.path.moveTo(0.04f * size, y0 + 0.05f * size);
            mark.path.lineTo(sign * 0.3f, y0);
            mark.path.lineTo(sign * 0.6f, bottom - t / 2);
            mark.path.lineTo(sign, -top + t / 2);
            mark.path.lineTo(sign + body.w + 0.12f * size, -top + t / 2);
            mark.w = sign + body.w + 0.12f * size;
            mark.up = top;
            mark.down = bottom;
            Group g = new Group();
            g.add(mark, shift, 0);
            g.add(body, shift + sign + 0.05f * size, 0);
            if (index != null) g.add(index, 0, y0 - 0.12f * size - index.down);
            g.w = shift + mark.w + 0.06f * size;
            return g;
        }

        private Box script(Node n, int level) {
            float size = size(level);
            Node baseNode = n.a;
            Box base = lay(baseNode, level);
            int small = Math.min(3, Math.max(level, 1) + 1);
            float ss = size(small);
            Box sup = n.c == null ? null : lay(n.c, small), sub = n.b == null ? null : lay(n.b, small);
            boolean isOp = baseNode != null && baseNode.kind == SYM && (baseNode.cls == BIG || baseNode.cls == FUNC);
            boolean stacked = baseNode != null && baseNode.limits && (level == 0 || !isOp);
            Group g = new Group();
            if (stacked) {
                float width = Math.max(base.w, Math.max(sup == null ? 0 : sup.w, sub == null ? 0 : sub.w));
                float gap = 0.13f * size;
                g.add(base, (width - base.w) / 2, 0);
                if (sup != null) g.add(sup, (width - sup.w) / 2, -(base.up + gap + sup.down));
                if (sub != null) g.add(sub, (width - sub.w) / 2, base.down + gap + sub.up);
                g.w = width;
                return g;
            }
            float raise = Math.max(base.up - 0.42f * ss, 0.42f * size);
            float lower = Math.max(base.down + 0.12f * ss, 0.2f * size);
            if (sup != null && sub != null) {
                float space = (lower - sub.up) - (-raise + sup.down);
                float need = 0.12f * size;
                if (space < need) {
                    raise += (need - space) / 2;
                    lower += (need - space) / 2;
                }
            }
            if (sub != null && sup == null) lower = Math.max(lower, sub.up - 0.5f * size * 0.8f);
            g.add(base, 0, 0);
            float x = base.w + 0.03f * size;
            boolean tallIntegral = baseNode != null && baseNode.integral && level == 0;
            if (sup != null) g.add(sup, x + (tallIntegral ? 0.12f * size : 0), -raise);
            if (sub != null) g.add(sub, x - (tallIntegral ? 0.18f * size : 0), lower);
            g.w += 0.04f * size;
            return g;
        }

        private static final String DRAWN = "()[]{}|‖⟨⟩⌊⌋⌈⌉";

        /** A bracket as tall as what it encloses. {@code mark} is one of ( ) [ ] { } | ‖ ⟨ ⟩ ⌊ ⌋ ⌈ ⌉. */
        private Box bracket(String mark, float up, float down, float size) {
            Stroke s = new Stroke();
            s.thick = Math.max(1.3f, 0.058f * size);
            float h = up + down;
            float w = (mark.equals("|") ? 0.24f : mark.equals("‖") ? 0.4f : mark.equals("{") || mark.equals("}") ? 0.5f : 0.36f) * size
                    + (mark.equals("(") || mark.equals(")") ? Math.min(0.2f * size, 0.03f * h) : 0);
            boolean flip = ")]}⟩⌋⌉".contains(mark);
            Path path = s.path;
            float top = -up, mid = (down - up) / 2;
            switch (mark) {
                case "(": case ")":
                    path.moveTo(0.8f * w, top);
                    path.cubicTo(0.1f * w, top + 0.28f * h, 0.1f * w, down - 0.28f * h, 0.8f * w, down);
                    break;
                case "[": case "]":
                    path.moveTo(0.8f * w, top);
                    path.lineTo(0.3f * w, top);
                    path.lineTo(0.3f * w, down);
                    path.lineTo(0.8f * w, down);
                    break;
                case "⌊": case "⌋":
                    path.moveTo(0.3f * w, top);
                    path.lineTo(0.3f * w, down);
                    path.lineTo(0.8f * w, down);
                    break;
                case "⌈": case "⌉":
                    path.moveTo(0.8f * w, top);
                    path.lineTo(0.3f * w, top);
                    path.lineTo(0.3f * w, down);
                    break;
                case "{": case "}": {
                    float curl = Math.min(0.14f * h, 0.3f * size);
                    path.moveTo(0.85f * w, top);
                    path.quadTo(0.5f * w, top, 0.5f * w, top + curl);
                    path.lineTo(0.5f * w, mid - curl);
                    path.quadTo(0.5f * w, mid, 0.14f * w, mid);
                    path.quadTo(0.5f * w, mid, 0.5f * w, mid + curl);
                    path.lineTo(0.5f * w, down - curl);
                    path.quadTo(0.5f * w, down, 0.85f * w, down);
                    break;
                }
                case "⟨": case "⟩":
                    path.moveTo(0.78f * w, top);
                    path.lineTo(0.22f * w, mid);
                    path.lineTo(0.78f * w, down);
                    break;
                case "‖":
                    path.moveTo(0.32f * w, top);
                    path.lineTo(0.32f * w, down);
                    path.moveTo(0.68f * w, top);
                    path.lineTo(0.68f * w, down);
                    break;
                default:
                    path.moveTo(0.5f * w, top);
                    path.lineTo(0.5f * w, down);
                    break;
            }
            if (flip) {
                android.graphics.Matrix mirror = new android.graphics.Matrix();
                mirror.setScale(-1, 1, w / 2, 0);
                path.transform(mirror);
            }
            s.w = w;
            s.up = up;
            s.down = down;
            return s;
        }

        private Box fenced(Box body, String left, String right, int level) {
            float size = size(level), axis = axis(size);
            float half = Math.max(body.up - axis, body.down + axis) + 0.06f * size;
            boolean tall = 2 * half > 1.25f * size;
            Group g = new Group();
            float x = 0;
            if (!left.isEmpty()) {
                Box mark = tall && DRAWN.contains(left) ? bracket(left, half + axis, half - axis, size) : new Glyph(left, size, roman, p);
                g.add(mark, 0, 0);
                x = mark.w;
            }
            g.add(body, x, 0);
            x += body.w;
            if (!right.isEmpty()) {
                Box mark = tall && DRAWN.contains(right) ? bracket(right, half + axis, half - axis, size) : new Glyph(right, size, roman, p);
                g.add(mark, x, 0);
            }
            return g;
        }

        private Box accent(Node n, int level) {
            float size = size(level), t = rule(size), gap = 0.09f * size;
            Box body = lay(n.a, level);
            Group g = new Group();
            g.add(body, 0, 0);
            float top = Math.max(body.up, 0.42f * size) + gap;
            if (n.s.equals("underline")) {
                Rule line = new Rule();
                line.w = body.w;
                line.up = -(body.down + gap);
                line.down = body.down + gap + t;
                g.add(line, 0, 0);
                return g;
            }
            if (n.s.equals("bar") || n.s.equals("overline")) {
                Rule line = new Rule();
                line.w = n.s.equals("bar") ? Math.max(body.w * 0.8f, 0.3f * size) : body.w;
                line.up = top + t;
                line.down = -top;
                g.add(line, (body.w - line.w) / 2, 0);
                return g;
            }
            if (n.s.equals("tilde") || n.s.equals("dot") || n.s.equals("ddot") || n.s.equals("check") || n.s.equals("breve")) {
                String mark = n.s.equals("tilde") ? "˜" : n.s.equals("dot") ? "˙" : n.s.equals("ddot") ? "¨" : n.s.equals("check") ? "ˇ" : "˘";
                Glyph glyph = new Glyph(mark, size, roman, p);
                // the lowest ink of the mark sits a small gap above the letter
                float lift = Math.max(body.up, 0.42f * size) + gap * 0.6f;
                g.add(glyph, (body.w - glyph.w) / 2 + 0.04f * size, -lift - glyph.down);
                return g;
            }
            Stroke s = new Stroke();
            s.thick = t;
            float w = n.s.equals("vec") ? Math.max(body.w, 0.45f * size) : Math.min(Math.max(body.w, 0.4f * size), 0.62f * size);
            float h = 0.17f * size;
            if (n.s.equals("vec")) {
                s.path.moveTo(0, -top - h / 2);
                s.path.lineTo(w, -top - h / 2);
                s.path.moveTo(w - h, -top - h);
                s.path.lineTo(w, -top - h / 2);
                s.path.lineTo(w - h, -top);
            } else { // hat
                s.path.moveTo(0, -top);
                s.path.lineTo(w / 2, -top - h);
                s.path.lineTo(w, -top);
            }
            s.w = w;
            s.up = top + h + t;
            g.add(s, (body.w - w) / 2 + 0.03f * size, 0);
            return g;
        }

        private Box grid(Node n, int level) {
            boolean stack = n.s.equals("substack");
            boolean aligned = n.s.startsWith("align") || n.s.equals("split") || n.s.equals("eqnarray");
            boolean lines = aligned || n.s.equals("gather") || n.s.equals("gathered") || n.s.equals("equation") || n.s.equals("multline")
                    || n.s.equals("dcases");
            boolean leftCols = n.s.endsWith("cases");
            // whole equations keep the large style; matrix and cases entries are set like running text
            int inner = stack ? Math.max(2, Math.min(3, level)) : lines ? level : Math.max(1, level);
            float size = size(stack ? inner : level), axis = axis(size);
            int cols = 0;
            for (List<Node> line : n.rows) cols = Math.max(cols, line.size());
            Box[][] cells = new Box[n.rows.size()][cols];
            float[] widths = new float[cols], ups = new float[n.rows.size()], downs = new float[n.rows.size()];
            for (int r = 0; r < n.rows.size(); r++) {
                ups[r] = 0.55f * size;
                downs[r] = 0.15f * size;
                for (int c = 0; c < n.rows.get(r).size(); c++) {
                    Box cell = lay(n.rows.get(r).get(c), inner);
                    cells[r][c] = cell;
                    widths[c] = Math.max(widths[c], cell.w);
                    ups[r] = Math.max(ups[r], cell.up);
                    downs[r] = Math.max(downs[r], cell.down);
                }
            }
            float rowGap = (stack ? 0.15f : lines ? 0.5f : 0.42f) * size, total = 0;
            for (int r = 0; r < ups.length; r++) total += ups[r] + downs[r] + (r > 0 ? rowGap : 0);
            Group g = new Group();
            float y = -(axis + total / 2);
            for (int r = 0; r < cells.length; r++) {
                y += ups[r];
                float x = 0;
                for (int c = 0; c < cols; c++) {
                    if (c > 0) x += (aligned ? (c % 2 == 1 ? 0.28f : 1.6f) : leftCols ? 1.1f : 0.95f) * size;
                    Box cell = cells[r][c];
                    if (cell != null) {
                        float dx = aligned ? (c % 2 == 0 ? widths[c] - cell.w : 0) : leftCols ? 0 : (widths[c] - cell.w) / 2;
                        g.add(cell, x + dx, y);
                    }
                    x += widths[c];
                }
                g.w = Math.max(g.w, x);
                y += downs[r] + rowGap;
            }
            g.up = Math.max(g.up, axis + total / 2);
            g.down = Math.max(g.down, total / 2 - axis);
            if (n.left.isEmpty() && n.right.isEmpty()) return g;
            Group padded = new Group();
            padded.add(g, 0.12f * size, 0);
            padded.w += 0.12f * size;
            return fenced(padded, n.left, n.right, level);
        }

        private Box boxed(Node n, int level) {
            float size = size(level), pad = 0.28f * size;
            Box body = lay(n.a, level);
            Stroke frame = new Stroke();
            frame.thick = rule(size);
            frame.path.addRect(0, -(body.up + pad), body.w + 2 * pad, body.down + pad, Path.Direction.CW);
            frame.w = body.w + 2 * pad;
            frame.up = body.up + pad + frame.thick;
            frame.down = body.down + pad + frame.thick;
            Group g = new Group();
            g.add(frame, 0, 0);
            g.add(body, pad, 0);
            return g;
        }
    }

    /** Lays out {@code latex} (without delimiters). Null when it cannot be read; the caller then shows the text. */
    static Box layout(String latex, float textSize, boolean display) {
        try {
            Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
            Node tree = new Reader(latex, p).table("");
            Node top = tree.rows.size() == 1 && tree.rows.get(0).size() == 1 ? tree.rows.get(0).get(0) : tree;
            if (top.kind == GRID) top.s = top.s.isEmpty() ? "aligned" : top.s;
            if (top.kind == ROW && top.list.isEmpty()) return null;
            Box box = new Layout(p, textSize).lay(top, display ? 0 : 1);
            return box.w > 0 ? box : null;
        } catch (RuntimeException | StackOverflowError e) {
            return null;
        }
    }

    // =============================================================================================
    // putting a formula on the screen
    /** A formula inside a line of text. */
    static final class Span extends ReplacementSpan {
        final String written;
        final boolean display;
        private final float maxWidth;
        private Box box;
        private float laidOutAt = -1, scale = 1;
        private final Paint ink = new Paint(Paint.ANTI_ALIAS_FLAG);

        Span(String written, float maxWidth) {
            this.written = written;
            this.display = isDisplay(written);
            this.maxWidth = maxWidth;
        }

        /** False when the formula cannot be drawn; the text is then shown as it was written. */
        boolean usable(float textSize) {
            return prepare(textSize) != null;
        }

        private Box prepare(float textSize) {
            if (textSize != laidOutAt) {
                box = layout(body(written), textSize, display);
                laidOutAt = textSize;
                scale = box == null || box.w <= maxWidth ? 1 : Math.max(0.4f, maxWidth / box.w);
            }
            return box;
        }

        @Override
        public int getSize(Paint paint, CharSequence text, int start, int end, Paint.FontMetricsInt fm) {
            Box b = prepare(paint.getTextSize());
            if (b == null) return 0;
            if (fm != null) {
                Paint.FontMetricsInt line = paint.getFontMetricsInt();
                int pad = Math.round(paint.getTextSize() * 0.12f);
                fm.ascent = Math.min(line.ascent, -(int) Math.ceil(b.up * scale) - pad);
                fm.descent = Math.max(line.descent, (int) Math.ceil(b.down * scale) + pad);
                fm.top = Math.min(line.top, fm.ascent);
                fm.bottom = Math.max(line.bottom, fm.descent);
            }
            return (int) Math.ceil(b.w * scale);
        }

        @Override
        public void draw(Canvas canvas, CharSequence text, int start, int end, float x, int top, int y, int bottom, Paint paint) {
            Box b = prepare(paint.getTextSize());
            if (b == null) return;
            ink.setColor(paint.getColor());
            canvas.save();
            canvas.translate(x, y);
            canvas.scale(scale, scale);
            b.draw(canvas, 0, 0, ink);
            canvas.restore();
        }
    }

    /** A formula on its own line, centred; put it in a sideways scroller for the wide ones. */
    static final class Block extends View {
        private final Box box;
        private final Paint ink = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final int pad;

        Block(Context c, Box box, int color) {
            super(c);
            this.box = box;
            ink.setColor(color);
            pad = Ui.dp(c, 6);
        }

        @Override
        protected void onMeasure(int widthSpec, int heightSpec) {
            int wanted = (int) Math.ceil(box.w) + 2 * pad;
            int width = MeasureSpec.getMode(widthSpec) == MeasureSpec.EXACTLY ? Math.max(wanted, MeasureSpec.getSize(widthSpec)) : wanted;
            setMeasuredDimension(width, (int) Math.ceil(box.up + box.down) + 2 * pad);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            box.draw(canvas, Math.max(pad, (getWidth() - box.w) / 2), pad + box.up, ink);
        }
    }
}
