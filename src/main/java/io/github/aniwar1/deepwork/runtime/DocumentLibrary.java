package io.github.aniwar1.deepwork.runtime;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.regex.Pattern;

import static io.github.aniwar1.deepwork.runtime.ResearchRun.Source;

final class DocumentLibrary {
    static final int MAX_BYTES = 5 * 1024 * 1024;

    private static final int MAX_CHARS = 300_000;
    private static final int CHUNK_SIZE = 620;
    private static final int CHUNK_OVERLAP = 90;
    private static final String FIXTURE_ID = "00111111-1111-4111-8111-111111111111";

    record Document(String id, String filename, String mediaType, String sha256, int bytes, int chunks, Instant createdAt) {}
    record Original(Document document, byte[] bytes) {}
    record PdfPage(String documentId, int page, int pageCount, String text) {}
    record Chunk(int ordinal, String locator, String text) {}
    private record Section(String locator, String text) {}

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final Clock clock;

    DocumentLibrary(JdbcTemplate jdbc, TransactionTemplate tx, Clock clock) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.clock = clock;
    }

    Document upload(String filename, byte[] bytes) {
        return ingest(UUID.randomUUID().toString(), filename, bytes);
    }

    Document sample() {
        byte[] content = """
                # Atlas 客户支持上线方案

                ## 试点范围
                首批开放给 40 位客户支持专员，观察期为两周。试点只覆盖公开帮助中心和已批准的内部操作指引。
                高风险退款与身份验证问题转交人工处理，客服专员保留最终决定权。

                ## 质量和审核
                周报记录首轮解决率、人工接管率和随机抽样中的引用正确率。任何涉及金额的建议必须标注原始政策条款。
                试点前两周每天随机抽查 30 条会话，由客服运营确认分类和证据。

                ## 回退与恢复
                连续两天抽检引用正确率低于 95%，暂停新流量，切回人工流程，保留任务记录供事后复盘。
                负责团队用稳定任务编号关联通知、执行检查点和最终处置记录。
                """.getBytes(StandardCharsets.UTF_8);
        try {
            return ingest(FIXTURE_ID, "Atlas 客户支持上线方案.md", content);
        } catch (org.springframework.dao.DuplicateKeyException existing) {
            return get(FIXTURE_ID);
        }
    }

    private Document ingest(String id, String filename, byte[] bytes) {
        if (bytes.length == 0 || bytes.length > MAX_BYTES) {
            throw new HttpProblem(400, "INVALID_DOCUMENT_SIZE");
        }
        String name = safeName(filename);
        String extension = name.substring(name.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
        String mediaType = mediaType(extension);
        List<Chunk> chunks;
        try {
            chunks = split(extract(extension, bytes));
        } catch (IOException | IllegalArgumentException invalid) {
            throw new HttpProblem(422, "DOCUMENT_PARSE_FAILED");
        }
        if (chunks.isEmpty()) {
            throw new HttpProblem(422, "DOCUMENT_HAS_NO_TEXT");
        }
        String digest = ContentDigest.sha256(bytes);
        long now = clock.millis();
        return tx.execute(ignored -> {
            jdbc.update("""
                    INSERT INTO documents(id, filename, media_type, digest, original, byte_size, chunk_count, created_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                    """, id, name, mediaType, digest, bytes, bytes.length, chunks.size(), now);
            jdbc.batchUpdate("INSERT INTO document_chunks(document_id, ordinal, locator, body) VALUES (?, ?, ?, ?)",
                    chunks, chunks.size(), (statement, chunk) -> {
                        statement.setString(1, id);
                        statement.setInt(2, chunk.ordinal());
                        statement.setString(3, chunk.locator());
                        statement.setString(4, chunk.text());
                    });
            return new Document(id, name, mediaType, digest, bytes.length, chunks.size(), Instant.ofEpochMilli(now));
        });
    }

    List<Document> list() {
        return jdbc.query("SELECT id, filename, media_type, digest, byte_size, chunk_count, created_at FROM documents "
                + "ORDER BY created_at DESC, id DESC LIMIT 100", (rs, row) -> metadata(rs));
    }

    Document get(String id) {
        return jdbc.query("SELECT id, filename, media_type, digest, byte_size, chunk_count, created_at FROM documents WHERE id = ?",
                (rs, row) -> metadata(rs), id).stream().findFirst()
                .orElseThrow(() -> new HttpProblem(404, "DOCUMENT_NOT_FOUND"));
    }

    Original original(String id) {
        return jdbc.query("SELECT * FROM documents WHERE id = ?",
                        (rs, row) -> new Original(metadata(rs), rs.getBytes("original")), id)
                .stream().findFirst().orElseThrow(() -> new HttpProblem(404, "DOCUMENT_NOT_FOUND"));
    }

    PdfPage pdfPage(String id, int page) {
        var file = original(id);
        if (!file.document().mediaType().equals("application/pdf")) {
            throw new HttpProblem(415, "PDF_REQUIRED");
        }
        try (var pdf = Loader.loadPDF(file.bytes())) {
            int pageCount = pdf.getNumberOfPages();
            if (page < 1 || page > pageCount) {
                throw new HttpProblem(404, "PDF_PAGE_NOT_FOUND");
            }
            String text = readPage(new PDFTextStripper(), pdf, page);
            return new PdfPage(id, page, pageCount, text.strip());
        } catch (IOException invalid) {
            throw new HttpProblem(422, "DOCUMENT_PARSE_FAILED");
        }
    }

    Chunk chunk(String id, int ordinal) {
        return jdbc.query("SELECT ordinal, locator, body FROM document_chunks WHERE document_id = ? AND ordinal = ?",
                (rs, row) -> new Chunk(rs.getInt(1), rs.getString(2), rs.getString(3)), id, ordinal)
                .stream().findFirst().orElseThrow(() -> new HttpProblem(404, "CHUNK_NOT_FOUND"));
    }

    void delete(String id) {
        try {
            tx.executeWithoutResult(ignored -> {
                jdbc.update("DELETE FROM document_chunks WHERE document_id = ?", id);
                if (jdbc.update("DELETE FROM documents WHERE id = ?", id) == 0) {
                    throw new HttpProblem(404, "DOCUMENT_NOT_FOUND");
                }
            });
        } catch (DataIntegrityViolationException referenced) {
            throw new HttpProblem(409, "DOCUMENT_REFERENCED");
        }
    }

    List<Source> search(String id, String query) {
        Document document = get(id);
        List<Chunk> chunks = jdbc.query("SELECT ordinal, locator, body FROM document_chunks WHERE document_id = ? ORDER BY ordinal",
                (rs, row) -> new Chunk(rs.getInt(1), rs.getString(2), rs.getString(3)), id);
        return PassageRanker.top(query, chunks, 4).stream()
                .map(chunk -> Source.document(document.filename(), document.id(), chunk.ordinal(), chunk.locator(), chunk.text()))
                .toList();
    }

    private static Document metadata(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new Document(rs.getString("id"), rs.getString("filename"), rs.getString("media_type"),
                rs.getString("digest"), rs.getInt("byte_size"), rs.getInt("chunk_count"),
                Instant.ofEpochMilli(rs.getLong("created_at")));
    }

    private static String safeName(String filename) {
        if (filename == null || filename.isBlank()) {
            throw new HttpProblem(400, "INVALID_FILENAME");
        }
        String normalized = filename.replace('\\', '/');
        String name = normalized.substring(normalized.lastIndexOf('/') + 1).strip();
        if (name.lastIndexOf('.') <= 0 || name.length() > 180 || name.codePoints().anyMatch(Character::isISOControl)) {
            throw new HttpProblem(400, "INVALID_FILENAME");
        }
        return name;
    }

    private static String mediaType(String extension) {
        return switch (extension) {
            case "pdf" -> "application/pdf";
            case "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
            case "txt", "md", "json", "xml", "csv" -> "text/plain";
            default -> throw new HttpProblem(415, "UNSUPPORTED_DOCUMENT_TYPE");
        };
    }

    private static List<Section> extract(String type, byte[] bytes) throws IOException {
        return switch (type) {
            case "pdf" -> pdfSections(bytes);
            case "docx" -> wordSections(bytes);
            default -> {
                String text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
                if (text.indexOf(0) >= 0) {
                    throw new IllegalArgumentException("Unexpected null character in a text file");
                }
                checkLength(0, text);
                yield type.equals("md") ? markdownSections(text) : List.of(new Section("正文", text));
            }
        };
    }

    private static List<Section> markdownSections(String text) {
        List<Section> sections = new ArrayList<>();
        var headings = Pattern.compile("(?m)^#{1,6}[ \\t]+([^\\r\\n]+)").matcher(text);
        int start = 0;
        String title = "Markdown 正文";
        while (headings.find()) {
            if (headings.start() > start) {
                sections.add(new Section(title, text.substring(start, headings.start())));
            }
            title = ResearchRun.Checkpoint.truncate(headings.group(1), 60, "Markdown 小节");
            start = headings.end();
        }
        sections.add(new Section(title, text.substring(start)));
        return sections;
    }

    private static List<Section> pdfSections(byte[] bytes) throws IOException {
        try (var pdf = Loader.loadPDF(bytes)) {
            if (pdf.getNumberOfPages() > 150) {
                throw new HttpProblem(422, "DOCUMENT_TOO_LARGE_TO_INDEX");
            }
            List<Section> sections = new ArrayList<>();
            PDFTextStripper reader = new PDFTextStripper();
            int total = 0;
            for (int page = 1; page <= pdf.getNumberOfPages(); page++) {
                String text = readPage(reader, pdf, page);
                total = checkLength(total, text);
                sections.add(new Section("PDF 第 " + page + " 页", text));
            }
            return sections;
        }
    }

    private static String readPage(PDFTextStripper reader, PDDocument pdf, int page) throws IOException {
        reader.setStartPage(page);
        reader.setEndPage(page);
        return reader.getText(pdf);
    }

    private static List<Section> wordSections(byte[] bytes) throws IOException {
        try (var doc = new XWPFDocument(new ByteArrayInputStream(bytes))) {
            List<Section> sections = new ArrayList<>();
            int total = 0;
            int position = 0;
            for (var block : doc.getBodyElements()) {
                position++;
                String text = switch (block) {
                    case org.apache.poi.xwpf.usermodel.XWPFParagraph paragraph -> paragraph.getText();
                    case org.apache.poi.xwpf.usermodel.XWPFTable table -> table.getText();
                    default -> "";
                };
                total = checkLength(total, text);
                if (!text.isBlank()) {
                    sections.add(new Section("Word 正文第 " + position + " 块", text));
                }
            }
            return sections;
        }
    }

    private static int checkLength(int total, String text) {
        if (text.length() > MAX_CHARS - total) {
            throw new HttpProblem(422, "DOCUMENT_TOO_LARGE_TO_INDEX");
        }
        return total + text.length();
    }

    private static List<Chunk> split(List<Section> sections) {
        List<Chunk> chunks = new ArrayList<>();
        int total = 0;
        for (Section section : sections) {
            total = checkLength(total, section.text());
            String text = Normalizer.normalize(section.text(), Normalizer.Form.NFC).strip();
            for (int start = 0; start < text.length();) {
                int end = Math.min(start + CHUNK_SIZE, text.length());
                if (end < text.length()) {
                    int paragraph = text.lastIndexOf('\n', end - 1);
                    if (paragraph >= start + CHUNK_SIZE / 2) {
                        end = paragraph + 1;
                    }
                    if (Character.isHighSurrogate(text.charAt(end - 1))) {
                        end--;
                    }
                }
                String excerpt = text.substring(start, end).strip();
                if (!excerpt.isBlank()) {
                    String locator = section.locator() + " · 字符 " + (start + 1) + "–" + end;
                    chunks.add(new Chunk(chunks.size() + 1, locator, excerpt));
                    if (chunks.size() > 1_200) {
                        throw new HttpProblem(422, "DOCUMENT_TOO_LARGE_TO_INDEX");
                    }
                }
                if (end == text.length()) {
                    break;
                }
                start = end - CHUNK_OVERLAP;
                if (Character.isLowSurrogate(text.charAt(start))) {
                    start--;
                }
            }
        }
        return chunks;
    }
}
