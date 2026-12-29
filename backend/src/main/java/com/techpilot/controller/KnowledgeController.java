package com.techpilot.controller;

import com.techpilot.rag.DocumentSummary;
import com.techpilot.rag.HybridRagService;
import com.techpilot.rag.HybridSearchResult;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/kb")
public class KnowledgeController {

    private final HybridRagService hybridRagService;

    public KnowledgeController(HybridRagService hybridRagService) {
        this.hybridRagService = hybridRagService;
    }

    @GetMapping("/documents")
    public List<DocumentSummary> listDocuments() {
        return hybridRagService.listDocuments();
    }

    @PostMapping(value = "/documents", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public DocumentSummary uploadDocument(
            @RequestPart("file") MultipartFile file,
            @RequestParam(value = "department", defaultValue = "all") String department
    ) throws IOException {
        return hybridRagService.ingest(file.getOriginalFilename(), file.getBytes(), department);
    }

    @DeleteMapping("/documents/{id}")
    public Map<String, Object> deleteDocument(@PathVariable long id) {
        boolean deleted = hybridRagService.deleteDocument(id);
        return Map.of("deleted", deleted, "id", id);
    }

    @GetMapping("/search")
    public HybridSearchResult debugSearch(
            @RequestParam("q") String query,
            @RequestParam(value = "department", defaultValue = "all") String department
    ) {
        return hybridRagService.hybridSearch(query, department);
    }
}
