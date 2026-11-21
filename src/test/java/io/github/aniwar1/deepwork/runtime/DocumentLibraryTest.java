package io.github.aniwar1.deepwork.runtime;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.DatabasePopulatorUtils;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.UUID;

import static org.assertj.core.api.Assertions.*;

class DocumentLibraryTest {
    private DocumentLibrary library;

    @BeforeEach
    void setup() {
        JdbcDataSource database = new JdbcDataSource();
        database.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        DatabasePopulatorUtils.execute(new ResourceDatabasePopulator(new ClassPathResource("runtime/schema.sql")), database);
        library = new DocumentLibrary(new JdbcTemplate(database),
                new TransactionTemplate(new DataSourceTransactionManager(database)), Clock.systemUTC());
    }

    @Test
    void readsRealOfficeAndPdfFilesWithOriginalProvenance() throws Exception {
        byte[] docx;
        try (var doc = new XWPFDocument(); var output = new ByteArrayOutputStream()) {
            doc.createParagraph().createRun().setText("The rollout requires an approved change record.");
            doc.write(output);
            docx = output.toByteArray();
        }
        var word = library.upload("rollout.docx", docx);
        assertThat(library.search(word.id(), "approved record").getFirst().locator()).contains("Word 正文第 1 块");
        assertThat(library.original(word.id()).bytes()).isEqualTo(docx);

        byte[] pdf;
        try (var doc = new PDDocument(); var output = new ByteArrayOutputStream()) {
            var first = new PDPage();
            var second = new PDPage();
            doc.addPage(first);
            doc.addPage(second);
            try (var content = new PDPageContentStream(doc, second)) {
                content.beginText();
                content.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 12);
                content.newLineAtOffset(75, 700);
                content.showText("Reconciliation happens at noon.");
                content.endText();
            }
            doc.save(output);
            pdf = output.toByteArray();
        }
        var document = library.upload("ledger.pdf", pdf);
        var result = library.search(document.id(), "reconciliation").getFirst();
        assertThat(result.locator()).contains("PDF 第 2 页");
        assertThat(result.excerpt()).contains("at noon");
    }

    @Test
    void ranksChineseSectionsAndRejectsUnsupportedOrEmptyUploads() {
        byte[] text = """
                # 人工审核
                退款与身份验证需要人工审核，运营确认后再执行。
                # 项目预算
                试点预算为八万元，分两批付款。
                """.getBytes(StandardCharsets.UTF_8);
        var document = library.upload("pilot.md", text);
        var results = library.search(document.id(), "退款的人工审核");
        assertThat(results).hasSize(1);
        assertThat(results.getFirst().locator()).startsWith("人工审核");
        assertThat(library.search(document.id(), "volcano")).isEmpty();
        assertThatThrownBy(() -> library.upload("image.png", new byte[]{1}))
                .isInstanceOf(HttpProblem.class).hasMessage("UNSUPPORTED_DOCUMENT_TYPE");
        assertThatThrownBy(() -> library.upload("blank.txt", "  ".getBytes(StandardCharsets.UTF_8)))
                .isInstanceOf(HttpProblem.class).hasMessage("DOCUMENT_HAS_NO_TEXT");
        assertThatThrownBy(() -> library.upload("bad.docx", new byte[]{1, 2, 3}))
                .isInstanceOf(HttpProblem.class).hasMessage("DOCUMENT_PARSE_FAILED");
        assertThat(library.list()).hasSize(1);
    }
}
