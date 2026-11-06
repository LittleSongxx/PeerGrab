package com.peergrab.presentation;

import com.peergrab.application.usecase.identity.FileUseCase;
import com.peergrab.domain.identity.model.StoredFile;
import com.peergrab.presentation.auth.CurrentUser;
import com.peergrab.shared.BizException;
import com.peergrab.shared.ErrorCode;
import com.peergrab.shared.Result;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 文件上传/下载。
 *
 * <ul>
 *   <li>POST /api/files（multipart）：purpose=STUDENT_CARD|DISPUTE_EVIDENCE；返回文件元数据 id。</li>
 *   <li>GET /api/files/{id}：仅 owner / ADMIN / ARBITRATOR 可读（见 FileUseCase）。</li>
 * </ul>
 *
 * <p>内容类型与大小限制由基础设施适配器按 peergrab.files.* 校验；本层只做参数解析。</p>
 */
@RestController
@RequestMapping("/api/files")
public class FileController {

    private final FileUseCase fileUseCase;

    public FileController(FileUseCase fileUseCase) {
        this.fileUseCase = fileUseCase;
    }

    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public Result<Map<String, Object>> upload(
            @RequestParam("file") MultipartFile file,
            @RequestParam(value = "purpose", defaultValue = "STUDENT_CARD") String purpose) {
        if (file == null || file.isEmpty()) {
            throw new BizException(ErrorCode.INVALID_ARGUMENT, "文件为空");
        }
        byte[] content;
        try {
            content = file.getBytes();
        } catch (IOException e) {
            throw new BizException(ErrorCode.INVALID_ARGUMENT, "读取上传文件失败");
        }
        StoredFile stored = fileUseCase.store(CurrentUser.get(), purpose,
                file.getOriginalFilename(), file.getContentType(), content);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("id", stored.id());
        data.put("fileId", String.valueOf(stored.id()));
        data.put("url", "/api/files/" + stored.id());
        data.put("fileName", stored.originalName());
        data.put("size", stored.sizeBytes());
        data.put("purpose", stored.purpose().name());
        data.put("originalName", stored.originalName());
        data.put("contentType", stored.contentType());
        data.put("sizeBytes", stored.sizeBytes());
        data.put("sha256", stored.sha256());
        return Result.ok(data);
    }

    @GetMapping("/{id}")
    public ResponseEntity<byte[]> download(@PathVariable long id) {
        FileUseCase.Loaded loaded = fileUseCase.load(CurrentUser.get(), CurrentUser.roles(), id);
        StoredFile file = loaded.file();
        String filename = file.originalName() == null || file.originalName().isBlank()
                ? "file-" + file.id() : file.originalName().replace("\"", "'");
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType(file.contentType()))
                .header(HttpHeaders.CONTENT_DISPOSITION, "inline; filename=\"" + filename + "\"")
                .header("X-Content-Type-Options", "nosniff")
                .body(loaded.bytes());
    }
}
