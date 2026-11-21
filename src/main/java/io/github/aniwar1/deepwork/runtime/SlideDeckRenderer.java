package io.github.aniwar1.deepwork.runtime;

import org.apache.poi.sl.usermodel.TextParagraph.TextAlign;
import org.apache.poi.xslf.usermodel.XMLSlideShow;
import org.apache.poi.xslf.usermodel.XSLFSlide;

import java.awt.Color;
import java.awt.Dimension;
import java.awt.geom.Rectangle2D;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.List;

import static io.github.aniwar1.deepwork.runtime.ResearchRun.*;

final class SlideDeckRenderer {
    static final String MEDIA_TYPE = "application/vnd.openxmlformats-officedocument.presentationml.presentation";
    private static final Color INK = new Color(0x17271F);
    private static final Color GREEN = new Color(0x166047);
    private static final Color PAPER = new Color(0xF3F6F2);
    private static final Color MUTED = new Color(0x526359);

    byte[] render(ResearchRun run) {
        try (XMLSlideShow slides = new XMLSlideShow(); ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            slides.setPageSize(new Dimension(960, 540));
            String title = run.mode() == Mode.BRIEFING ? "研究简报" : "证据演示文稿";
            var cover = page(slides, run, "DEEPWORK");
            text(cover, title, 55, 110, 850, 85, 48, INK, true);
            text(cover, Checkpoint.truncate(run.question(), 170, ""), 57, 217, 810, 165, 26, MUTED, false);

            Report report = run.checkpoint().report();
            int ordinal = 1;
            for (Finding finding : report.findings()) {
                findingSlides(slides, run, finding, ordinal++);
            }
            if (!report.openQuestions().isEmpty()) {
                for (String question : report.openQuestions()) {
                    var slide = page(slides, run, "OPEN QUESTION");
                    text(slide, "待核实", 55, 97, 850, 48, 34, INK, true);
                    text(slide, question, 55, 166, 850, 280, 20, MUTED, false);
                }
            }
            sourceSlides(slides, run);
            slides.write(output);
            return output.toByteArray();
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    private void findingSlides(XMLSlideShow slides, ResearchRun run, Finding finding, int index) {
        String remaining = finding.text();
        int part = 1;
        while (!remaining.isEmpty()) {
            String segment = Checkpoint.truncate(remaining, 440, "");
            var slide = page(slides, run, "FINDING " + index);
            text(slide, "关键发现 " + index + (part == 1 ? "" : " · 续"), 55, 97, 850, 56, 36, INK, true);
            text(slide, segment, 55, 174, 850, 275, 21, INK, false);
            text(slide, "引用  " + String.join("  /  ", finding.sourceIds()), 55, 451, 850, 30, 15, GREEN, true);
            remaining = remaining.substring(segment.length()).stripLeading();
            part++;
        }
    }

    private void sourceSlides(XMLSlideShow slides, ResearchRun run) {
        List<Source> sources = run.checkpoint().sources();
        for (int start = 0; start < sources.size(); start += 5) {
            var slide = page(slides, run, "EVIDENCE");
            text(slide, "引用来源", 55, 92, 850, 60, 36, INK, true);
            for (int index = start; index < Math.min(start + 5, sources.size()); index++) {
                Source source = sources.get(index);
                int y = 165 + (index - start) * 60;
                text(slide, source.id() + "  " + Checkpoint.truncate(source.title(), 74, ""), 55, y, 850, 28, 17, INK, true);
                String detail = source.kind() == SourceKind.DOCUMENT ? source.locator() : source.url();
                var url = text(slide, Checkpoint.truncate(detail, 110, ""), 55, y + 25, 850, 25, 12, GREEN, false);
                if (source.kind() == SourceKind.WEB) {
                    url.createHyperlink().setAddress(source.url());
                }
            }
        }
    }

    private XSLFSlide page(XMLSlideShow slides, ResearchRun run, String label) {
        var slide = slides.createSlide();
        slide.getBackground().setFillColor(PAPER);
        text(slide, label, 55, 49, 850, 32, 14, GREEN, true);
        text(slide, run.id() + "   /   " + slides.getSlides().size(), 55, 502, 850, 24, 10, MUTED, false);
        return slide;
    }

    private org.apache.poi.xslf.usermodel.XSLFTextRun text(XSLFSlide slide, String content, int x, int y,
            int width, int height, double size, Color color, boolean bold) {
        var box = slide.createTextBox();
        box.setAnchor(new Rectangle2D.Double(x, y, width, height));
        box.setWordWrap(true);
        var paragraph = box.addNewTextParagraph();
        paragraph.setTextAlign(TextAlign.LEFT);
        var run = paragraph.addNewTextRun();
        run.setText(content.replaceAll("[\\p{Cc}&&[^\\n\\t]]", "").replace('\n', ' '));
        run.setFontSize(size);
        run.setFontColor(color);
        run.setBold(bold);
        return run;
    }
}
