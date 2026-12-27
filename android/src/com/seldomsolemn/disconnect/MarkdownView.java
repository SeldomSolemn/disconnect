package com.seldomsolemn.disconnect;

import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.graphics.Typeface;
import android.net.Uri;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextPaint;
import android.text.method.LinkMovementMethod;
import android.text.style.BackgroundColorSpan;
import android.text.style.ClickableSpan;
import android.text.style.ForegroundColorSpan;
import android.text.style.StrikethroughSpan;
import android.text.style.StyleSpan;
import android.text.style.TypefaceSpan;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.TableLayout;
import android.widget.TableRow;
import android.widget.TextView;

import org.commonmark.ext.gfm.strikethrough.Strikethrough;
import org.commonmark.ext.gfm.strikethrough.StrikethroughExtension;
import org.commonmark.ext.gfm.tables.TableBlock;
import org.commonmark.ext.gfm.tables.TableCell;
import org.commonmark.ext.gfm.tables.TablesExtension;
import org.commonmark.node.BlockQuote;
import org.commonmark.node.BulletList;
import org.commonmark.node.Code;
import org.commonmark.node.Emphasis;
import org.commonmark.node.FencedCodeBlock;
import org.commonmark.node.HardLineBreak;
import org.commonmark.node.Heading;
import org.commonmark.node.HtmlBlock;
import org.commonmark.node.HtmlInline;
import org.commonmark.node.Image;
import org.commonmark.node.IndentedCodeBlock;
import org.commonmark.node.Link;
import org.commonmark.node.LinkReferenceDefinition;
import org.commonmark.node.ListItem;
import org.commonmark.node.Node;
import org.commonmark.node.OrderedList;
import org.commonmark.node.Paragraph;
import org.commonmark.node.SoftLineBreak;
import org.commonmark.node.SourceSpan;
import org.commonmark.node.StrongEmphasis;
import org.commonmark.node.Text;
import org.commonmark.node.ThematicBreak;
import org.commonmark.parser.IncludeSourceSpans;
import org.commonmark.parser.Parser;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Shows Markdown as native views: text with spans, code blocks that scroll sideways, real tables,
 * drawn formulas. Nothing in the text is ever interpreted as HTML and images are never fetched.
 * Formulas are drawn in running text only; in code they stay exactly as written.
 *
 * While a reply streams in, setMarkdown is called again and again with a longer text. Blocks whose
 * source did not change keep their views, so only the end is rebuilt.
 */
final class MarkdownView extends LinearLayout {
    private static final Parser PARSER = Parser.builder()
            .extensions(Arrays.asList(TablesExtension.create(), StrikethroughExtension.create()))
            .includeSourceSpans(IncludeSourceSpans.BLOCKS)
            .build();

    private final List<String> keys = new ArrayList<>();
    private List<String> formulas = new ArrayList<>();
    private float textSp = 16;
    private int textColor = R.color.text;

    MarkdownView(Context context) {
        super(context);
        setOrientation(VERTICAL);
    }

    /** Leaves out the first lines of a table until they are one: before that they are a row of bare | signs. */
    static String withoutTableStart(String text) {
        int last = text.lastIndexOf('\n') + 1;
        if (!text.startsWith("|", last)) return text;
        int before = last == 0 ? 0 : text.lastIndexOf('\n', last - 2) + 1;
        int start = last;
        if (last > 0 && text.startsWith("|", before)) {
            int earlier = before == 0 ? 0 : text.lastIndexOf('\n', before - 2) + 1;
            if (before > 0 && text.startsWith("|", earlier)) return text; // the table is there and grows
            if (bars(text.substring(last)) >= bars(text.substring(before, last))) return text;
            start = before;
        }
        int fences = 0;
        for (String line : text.substring(0, start).split("\n")) if (line.trim().startsWith("```")) fences++;
        return fences % 2 == 1 ? text : text.substring(0, start);
    }

    private static int bars(String line) {
        int n = 0;
        for (int i = 0; i < line.length(); i++) if (line.charAt(i) == '|') n++;
        return n;
    }

    void setMarkdown(String original, boolean complete) {
        Node doc;
        // formulas are taken out before Markdown is read, so that their _ * and \ are left alone
        List<String> found = new ArrayList<>();
        String text = original;
        try {
            text = Tex.extract(complete ? original : withoutTableStart(original), found);
            doc = PARSER.parse(text);
            formulas = found;
        } catch (RuntimeException e) {
            removeAllViews();
            keys.clear();
            addView(paragraph(original));
            return;
        }
        List<Node> blocks = new ArrayList<>();
        for (Node n = doc.getFirstChild(); n != null; n = n.getNext()) {
            if (!(n instanceof LinkReferenceDefinition)) blocks.add(n);
        }
        for (int i = 0; i < blocks.size(); i++) {
            Node block = blocks.get(i);
            // the last block may still be growing: colour its code only once it is complete
            boolean settled = complete || i < blocks.size() - 1;
            String key = (settled ? "1" : "0") + block.getClass().getSimpleName() + source(block, text);
            if (i < keys.size() && keys.get(i).equals(key)) continue;
            if (i < keys.size() && !settled && block instanceof FencedCodeBlock && growCode(getChildAt(i), (FencedCodeBlock) block)) {
                keys.set(i, key);
                continue;
            }
            View view = blockView(block, settled, true);
            if (i < keys.size()) {
                removeViewAt(i);
                addView(view, i);
                keys.set(i, key);
            } else {
                addView(view);
                keys.add(key);
            }
        }
        while (keys.size() > blocks.size()) {
            removeViewAt(keys.size() - 1);
            keys.remove(keys.size() - 1);
        }
    }

    /** A code block that is still being written keeps its view (and its sideways scroll position). */
    private boolean growCode(View existing, FencedCodeBlock block) {
        Object tag = existing.getTag();
        if (!("code:" + language(block)).equals(tag)) return false;
        TextView body = existing.findViewWithTag("body");
        if (body == null) return false;
        body.setText(stripTrailingNewline(plain(block.getLiteral())));
        return true;
    }

    private static String language(FencedCodeBlock block) {
        String info = block.getInfo() == null ? "" : block.getInfo().trim();
        return info.isEmpty() ? "" : info.split("\\s+")[0].toLowerCase();
    }

    private String source(Node block, String text) {
        List<SourceSpan> spans = block.getSourceSpans();
        if (spans.isEmpty()) return String.valueOf(System.identityHashCode(block));
        int start = spans.get(0).getInputIndex();
        SourceSpan last = spans.get(spans.size() - 1);
        int end = Math.min(text.length(), last.getInputIndex() + last.getLength());
        return start <= end ? Tex.restore(text.substring(start, end), formulas) : "";
    }

    private String plain(String s) {
        return s == null ? "" : Tex.restore(s, formulas);
    }

    // ---- blocks ---------------------------------------------------------------------------
    private LayoutParams blockParams(boolean topLevel) {
        LayoutParams p = new LayoutParams(Ui.MATCH, Ui.WRAP);
        p.bottomMargin = Ui.dp(getContext(), topLevel ? 12 : 6);
        return p;
    }

    private View blockView(Node node, boolean settled, boolean topLevel) {
        View view = build(node, settled);
        view.setLayoutParams(blockParams(topLevel));
        return view;
    }

    private View build(Node node, boolean settled) {
        Context c = getContext();
        if (node instanceof Paragraph) {
            return paragraphOrFormulas(node, settled);
        }
        if (node instanceof Heading) {
            int level = ((Heading) node).getLevel();
            TextView t = paragraph(inline(node));
            t.setTypeface(Typeface.DEFAULT_BOLD);
            t.setTextSize(TypedValue.COMPLEX_UNIT_SP, level == 1 ? textSp * 1.38f : level == 2 ? textSp * 1.22f : level == 3 ? textSp * 1.1f : textSp);
            t.setPadding(0, Ui.dp(c, level <= 2 ? 6 : 2), 0, 0);
            return t;
        }
        if (node instanceof FencedCodeBlock) {
            FencedCodeBlock code = (FencedCodeBlock) node;
            return codeBlock(stripTrailingNewline(plain(code.getLiteral())), language(code), settled);
        }
        if (node instanceof IndentedCodeBlock) {
            return codeBlock(stripTrailingNewline(plain(((IndentedCodeBlock) node).getLiteral())), "", settled);
        }
        if (node instanceof BlockQuote) {
            LinearLayout row = Ui.row(c);
            row.setGravity(Gravity.TOP);
            View bar = new View(c);
            bar.setBackgroundColor(Ui.color(c, R.color.border));
            row.addView(bar, new LayoutParams(Ui.dp(c, 3), Ui.MATCH));
            LinearLayout body = Ui.column(c);
            body.setPadding(Ui.dp(c, 12), Ui.dp(c, 2), 0, 0);
            int saved = textColor;
            textColor = R.color.muted;
            for (Node child = node.getFirstChild(); child != null; child = child.getNext()) body.addView(blockView(child, settled, false));
            textColor = saved;
            row.addView(body, new LayoutParams(0, Ui.WRAP, 1));
            return row;
        }
        if (node instanceof BulletList || node instanceof OrderedList) {
            LinearLayout list = Ui.column(c);
            int number = node instanceof OrderedList && ((OrderedList) node).getMarkerStartNumber() != null
                    ? ((OrderedList) node).getMarkerStartNumber() : 1;
            for (Node item = node.getFirstChild(); item != null; item = item.getNext()) {
                if (!(item instanceof ListItem)) continue;
                LinearLayout row = Ui.row(c);
                row.setGravity(Gravity.TOP);
                TextView marker = Ui.text(c, node instanceof OrderedList ? (number++) + "." : "•", textSp, textColor);
                marker.setGravity(Gravity.END);
                marker.setMinWidth(Ui.dp(c, 22));
                marker.setPadding(0, 0, Ui.dp(c, 8), 0);
                row.addView(marker, new LayoutParams(Ui.WRAP, Ui.WRAP));
                LinearLayout body = Ui.column(c);
                for (Node child = item.getFirstChild(); child != null; child = child.getNext()) {
                    View v = build(child, settled);
                    LayoutParams p = new LayoutParams(Ui.MATCH, Ui.WRAP);
                    p.bottomMargin = Ui.dp(c, child.getNext() == null ? 4 : 6);
                    body.addView(v, p);
                }
                row.addView(body, new LayoutParams(0, Ui.WRAP, 1));
                list.addView(row, new LayoutParams(Ui.MATCH, Ui.WRAP));
            }
            return list;
        }
        if (node instanceof ThematicBreak) {
            LinearLayout wrap = Ui.column(c);
            View line = new View(c);
            line.setBackgroundColor(Ui.color(c, R.color.border));
            LayoutParams p = new LayoutParams(Ui.MATCH, Math.max(1, Ui.dp(c, 1)));
            p.topMargin = Ui.dp(c, 6);
            p.bottomMargin = Ui.dp(c, 6);
            wrap.addView(line, p);
            return wrap;
        }
        if (node instanceof TableBlock) {
            return table((TableBlock) node);
        }
        if (node instanceof HtmlBlock) {
            TextView t = paragraph(plain(((HtmlBlock) node).getLiteral()));
            t.setTypeface(Typeface.MONOSPACE);
            t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
            return t;
        }
        // anything unknown: show what is inside it
        LinearLayout box = Ui.column(c);
        for (Node child = node.getFirstChild(); child != null; child = child.getNext()) box.addView(blockView(child, settled, false));
        return box;
    }

    private static String stripTrailingNewline(String s) {
        if (s == null) return "";
        return s.endsWith("\n") ? s.substring(0, s.length() - 1) : s;
    }

    private TextView paragraph(CharSequence text) {
        TextView t = Ui.text(getContext(), text, textSp, textColor);
        t.setLineSpacing(0, 1.28f);
        if (text instanceof Spanned && ((Spanned) text).getSpans(0, text.length(), ClickableSpan.class).length > 0) {
            t.setMovementMethod(LinkMovementMethod.getInstance());
            t.setLinkTextColor(Ui.color(getContext(), R.color.accent));
        }
        return t;
    }

    private View codeBlock(String code, String lang, boolean settled) {
        Context c = getContext();
        LinearLayout box = Ui.column(c);
        box.setTag("code:" + lang);
        box.setBackground(Ui.round(c, Ui.color(c, R.color.code_bg), 14, Ui.color(c, R.color.border)));
        box.setClipToOutline(true);
        LinearLayout head = Ui.row(c);
        head.setPadding(Ui.dp(c, 14), 0, 0, 0);
        TextView label = Ui.text(c, lang.isEmpty() ? "Text" : Sheets.capital(lang), 13, R.color.muted);
        Ui.medium(label);
        head.addView(label, new LayoutParams(0, Ui.WRAP, 1));
        android.widget.ImageView copy = Ui.quietIcon(c, R.drawable.ic_copy, "Copy code");
        copy.setOnClickListener(v -> {
            TextView now = box.findViewWithTag("body");
            Ui.copy(c, now == null ? code : now.getText().toString());
        });
        head.addView(copy);
        box.addView(head, new LayoutParams(Ui.MATCH, Ui.WRAP));
        HorizontalScrollView scroll = new HorizontalScrollView(c);
        scroll.setHorizontalScrollBarEnabled(false);
        TextView body = Ui.text(c, settled ? Highlighter.highlight(c, code, lang) : code, 13, R.color.text);
        body.setTypeface(Typeface.MONOSPACE);
        body.setLineSpacing(0, 1.3f);
        body.setPadding(Ui.dp(c, 14), 0, Ui.dp(c, 14), Ui.dp(c, 14));
        body.setHorizontallyScrolling(true);
        body.setTag("body");
        if (settled) body.setTextIsSelectable(true);
        scroll.addView(body);
        box.addView(scroll, new LayoutParams(Ui.MATCH, Ui.WRAP));
        return box;
    }

    private View table(TableBlock block) {
        Context c = getContext();
        HorizontalScrollView scroll = new HorizontalScrollView(c);
        scroll.setHorizontalScrollBarEnabled(false);
        TableLayout table = new TableLayout(c);
        table.setBackground(Ui.round(c, 0, 0, Ui.color(c, R.color.border)));
        int pad = Math.max(1, Ui.dp(c, 1));
        table.setPadding(pad, pad, 0, 0);
        for (Node section = block.getFirstChild(); section != null; section = section.getNext()) {
            for (Node rowNode = section.getFirstChild(); rowNode != null; rowNode = rowNode.getNext()) {
                TableRow row = new TableRow(c);
                for (Node cellNode = rowNode.getFirstChild(); cellNode != null; cellNode = cellNode.getNext()) {
                    if (!(cellNode instanceof TableCell)) continue;
                    TableCell cell = (TableCell) cellNode;
                    TextView t = Ui.text(c, inline(cell), 14.5f, textColor);
                    if (cell.isHeader()) {
                        t.setTypeface(Typeface.DEFAULT_BOLD);
                        t.setBackgroundColor(Ui.color(c, R.color.surface));
                    }
                    t.setPadding(Ui.dp(c, 11), Ui.dp(c, 7), Ui.dp(c, 11), Ui.dp(c, 7));
                    t.setMaxWidth(Ui.dp(c, 260));
                    if (cell.getAlignment() == TableCell.Alignment.RIGHT) t.setGravity(Gravity.END);
                    else if (cell.getAlignment() == TableCell.Alignment.CENTER) t.setGravity(Gravity.CENTER_HORIZONTAL);
                    LinearLayout frame = new LinearLayout(c);
                    frame.setBackgroundColor(Ui.color(c, R.color.border));
                    frame.setPadding(0, 0, pad, pad);
                    t.setBackgroundColor(Ui.color(c, cell.isHeader() ? R.color.surface : R.color.bg));
                    frame.addView(t, new LayoutParams(Ui.MATCH, Ui.MATCH));
                    row.addView(frame, new TableRow.LayoutParams(Ui.WRAP, Ui.MATCH));
                }
                table.addView(row);
            }
        }
        scroll.addView(table);
        return scroll;
    }

    // ---- inline text ----------------------------------------------------------------------
    private CharSequence inline(Node parent) {
        SpannableStringBuilder out = new SpannableStringBuilder();
        appendInline(parent, out);
        drawFormulas(out);
        return out;
    }

    // ---- formulas -------------------------------------------------------------------------
    private float textPx() {
        return TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, textSp, getResources().getDisplayMetrics());
    }

    /** The widest a formula inside a line may be before it is scaled down to fit. */
    private float lineWidth() {
        return getResources().getDisplayMetrics().widthPixels - Ui.dp(getContext(), 56);
    }

    /** Swaps each formula marker for the formula as written, drawn by a span. Unreadable ones stay as text. */
    private void drawFormulas(SpannableStringBuilder out) {
        String text = out.toString();
        int open = Tex.nextPlaceholder(text, 0);
        if (open < 0) return;
        int shift = 0;
        while (open >= 0) {
            int close = Tex.placeholderEnd(text, open);
            if (close < 0) break;
            int index = Tex.index(text, open, close);
            String written = index >= 0 && index < formulas.size() ? formulas.get(index) : "";
            String shown = written.replace('\n', ' ');
            int at = open + shift;
            out.replace(at, at + close + 1 - open, shown);
            Tex.Span span = new Tex.Span(written, lineWidth());
            if (!shown.isEmpty() && span.usable(textPx())) out.setSpan(span, at, at + shown.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            shift += shown.length() - (close + 1 - open);
            open = Tex.nextPlaceholder(text, close + 1);
        }
    }

    /** A paragraph. Formulas written to stand on their own line ($$…$$, \[…\]) are set apart and centred. */
    private View paragraphOrFormulas(Node node, boolean settled) {
        SpannableStringBuilder raw = new SpannableStringBuilder();
        appendInline(node, raw);
        String text = raw.toString();
        List<View> parts = new ArrayList<>();
        int from = 0, open = Tex.nextPlaceholder(text, 0);
        while (open >= 0) {
            int close = Tex.placeholderEnd(text, open);
            if (close < 0) break;
            int index = Tex.index(text, open, close);
            String written = index >= 0 && index < formulas.size() ? formulas.get(index) : "";
            Tex.Box box = Tex.isDisplay(written) ? Tex.layout(Tex.body(written), textPx(), true) : null;
            if (box != null) {
                addText(parts, raw, from, open, settled);
                parts.add(formulaBlock(box, written));
                from = close + 1;
            }
            open = Tex.nextPlaceholder(text, close + 1);
        }
        if (parts.isEmpty()) return textPart(raw, settled);
        addText(parts, raw, from, raw.length(), settled);
        if (parts.size() == 1) return parts.get(0);
        LinearLayout box = Ui.column(getContext());
        for (int i = 0; i < parts.size(); i++) {
            LayoutParams p = new LayoutParams(Ui.MATCH, Ui.WRAP);
            if (i > 0) p.topMargin = Ui.dp(getContext(), 8);
            box.addView(parts.get(i), p);
        }
        return box;
    }

    private void addText(List<View> parts, SpannableStringBuilder raw, int from, int to, boolean settled) {
        while (from < to && Character.isWhitespace(raw.charAt(from))) from++;
        while (to > from && Character.isWhitespace(raw.charAt(to - 1))) to--;
        if (from < to) parts.add(textPart((SpannableStringBuilder) raw.subSequence(from, to), settled));
    }

    private TextView textPart(SpannableStringBuilder text, boolean settled) {
        drawFormulas(text);
        TextView t = paragraph(text);
        if (settled && t.getMovementMethod() == null) t.setTextIsSelectable(true);
        return t;
    }

    private View formulaBlock(Tex.Box box, String written) {
        Context c = getContext();
        HorizontalScrollView scroll = new HorizontalScrollView(c);
        scroll.setHorizontalScrollBarEnabled(false);
        scroll.setFillViewport(true);
        Tex.Block view = new Tex.Block(c, box, Ui.color(c, textColor));
        view.setContentDescription(Tex.body(written).trim());
        view.setOnLongClickListener(v -> {
            Ui.copy(c, written);
            return true;
        });
        scroll.addView(view, new HorizontalScrollView.LayoutParams(Ui.WRAP, Ui.WRAP));
        return scroll;
    }

    private void appendInline(Node parent, SpannableStringBuilder out) {
        Context c = getContext();
        for (Node n = parent.getFirstChild(); n != null; n = n.getNext()) {
            int start = out.length();
            if (n instanceof Text) {
                out.append(((Text) n).getLiteral());
            } else if (n instanceof Code) {
                out.append(plain(((Code) n).getLiteral()));
                out.setSpan(new TypefaceSpan("monospace"), start, out.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                out.setSpan(new BackgroundColorSpan(Ui.color(c, R.color.surface2)), start, out.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            } else if (n instanceof StrongEmphasis) {
                appendInline(n, out);
                out.setSpan(new StyleSpan(Typeface.BOLD), start, out.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            } else if (n instanceof Emphasis) {
                appendInline(n, out);
                out.setSpan(new StyleSpan(Typeface.ITALIC), start, out.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            } else if (n instanceof Strikethrough) {
                appendInline(n, out);
                out.setSpan(new StrikethroughSpan(), start, out.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            } else if (n instanceof Link) {
                appendInline(n, out);
                if (out.length() == start) out.append(plain(((Link) n).getDestination()));
                link(out, start, plain(((Link) n).getDestination()));
            } else if (n instanceof Image) {
                SpannableStringBuilder alt = new SpannableStringBuilder();
                appendInline(n, alt);
                out.append("[image: ").append(alt.length() == 0 ? "untitled" : alt.toString()).append("]");
                link(out, start, plain(((Image) n).getDestination()));
            } else if (n instanceof SoftLineBreak) {
                out.append(' ');
            } else if (n instanceof HardLineBreak) {
                out.append('\n');
            } else if (n instanceof HtmlInline) {
                out.append(plain(((HtmlInline) n).getLiteral()));
            } else {
                appendInline(n, out);
            }
        }
    }

    private void link(SpannableStringBuilder out, int start, String destination) {
        Context c = getContext();
        final Uri uri = destination == null ? null : Uri.parse(destination);
        String scheme = uri == null || uri.getScheme() == null ? "" : uri.getScheme().toLowerCase();
        if (!scheme.equals("http") && !scheme.equals("https") && !scheme.equals("mailto")) return;
        out.setSpan(new ClickableSpan() {
            @Override
            public void onClick(View widget) {
                try {
                    c.startActivity(new Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                } catch (ActivityNotFoundException e) {
                    Ui.toast(c, "No app can open that link.");
                }
            }

            @Override
            public void updateDrawState(TextPaint paint) {
                paint.setColor(Ui.color(c, R.color.accent));
                paint.setUnderlineText(true);
            }
        }, start, out.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        out.setSpan(new ForegroundColorSpan(Ui.color(c, R.color.accent)), start, out.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
    }
}
