package io.github.aniwar1.deepwork.runtime;

import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/v1")
class DocumentController {
    private final DocumentLibrary library;
    private final ResearchBackend backend;

    DocumentController(DocumentLibrary library, ResearchBackend backend) {
        this.library = library;
        this.backend = backend;
    }

    @GetMapping("/workspace")
    ResponseEntity<Map<String, String>> workspace() {
        return ok(Map.of("backend", backend.name()));
    }

    @PostMapping(value = "/documents", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    ResponseEntity<DocumentLibrary.Document> upload(@RequestPart MultipartFile file) throws IOException {
        if (file.getSize() > DocumentLibrary.MAX_BYTES) {
            throw new HttpProblem(413, "DOCUMENT_TOO_LARGE");
        }
        var document = library.upload(file.getOriginalFilename(), file.getBytes());
        return ResponseEntity.created(URI.create("/api/v1/documents/" + document.id()))
                .cacheControl(CacheControl.noStore()).body(document);
    }

    @PostMapping("/documents/sample")
    ResponseEntity<DocumentLibrary.Document> sample() {
        return ok(library.sample());
    }

    @GetMapping("/documents")
    ResponseEntity<List<DocumentLibrary.Document>> list() {
        return ok(library.list());
    }

    @GetMapping("/documents/{id}")
    ResponseEntity<DocumentLibrary.Document> metadata(@PathVariable String id) {
        return ok(library.get(id));
    }

    @GetMapping("/documents/{id}/file")
    ResponseEntity<byte[]> original(@PathVariable String id) {
        var file = library.original(id);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .headers(headers -> headers.setContentDisposition(ContentDisposition.attachment()
                        .filename(file.document().filename(), StandardCharsets.UTF_8).build()))
                .body(file.bytes());
    }

    @GetMapping("/documents/{id}/chunks/{ordinal}")
    ResponseEntity<DocumentLibrary.Chunk> chunk(@PathVariable String id, @PathVariable int ordinal) {
        return ok(library.chunk(id, ordinal));
    }

    @GetMapping("/documents/{id}/pages/{page}")
    ResponseEntity<DocumentLibrary.PdfPage> pdfPage(@PathVariable String id, @PathVariable int page) {
        return ok(library.pdfPage(id, page));
    }

    @DeleteMapping("/documents/{id}")
    ResponseEntity<Void> delete(@PathVariable String id) {
        library.delete(id);
        return ResponseEntity.noContent().build();
    }

    private <T> ResponseEntity<T> ok(T body) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
    }
}
