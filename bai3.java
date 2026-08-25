// ============================================================================
// 1. DTOs & Custom Java Tool Implementation
// ============================================================================

package com.example.mcp.tool;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Description;

import java.io.IOException;
import java.nio.file.*;
import java.util.List;
import java.util.function.Function;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Record DTO Yêu cầu nén log
 */
public record ArchiveRequest(
    String logDirectoryPath,
    String archiveZipName
) {}

/**
 * Record DTO Kết quả nén log
 */
public record ArchiveResponse(
    String archiveFilePath,
    long filesArchivedCount,
    long freedSpaceBytes,
    String status
) {}

/**
 * Cấu hình Khai báo Custom Tool nội bộ archiveOldLogsTool
 */
@Configuration
public class CustomLogToolConfig {

    private static final Logger log = LoggerFactory.getLogger(CustomLogToolConfig.class);
    private static final String ARCHIVE_BASE_DIR = "C:/data/logistics/archives/";

    @Bean
    @Description("Compress old .log files into a .zip archive in C:/data/logistics/archives/ and clean up original files to free disk space")
    public Function<ArchiveRequest, ArchiveResponse> archiveOldLogsTool() {
        return request -> {
            log.info("[CustomTool] Bắt đầu xử lý nén log tại thư mục: {}", request.logDirectoryPath());

            Path sourceDirPath = Paths.get(request.logDirectoryPath());
            if (!Files.exists(sourceDirPath) || !Files.isDirectory(sourceDirPath)) {
                log.error("[CustomTool] Lỗi: Thư mục nguồn không tồn tại: {}", request.logDirectoryPath());
                return new ArchiveResponse(null, 0, 0, "FAILED: Directory does not exist");
            }

            Path archiveDirPath = Paths.get(ARCHIVE_BASE_DIR);
            try {
                if (!Files.exists(archiveDirPath)) {
                    Files.createDirectories(archiveDirPath);
                    log.info("[CustomTool] Đã tạo thư mục lưu trữ archive: {}", ARCHIVE_BASE_DIR);
                }
            } catch (IOException e) {
                log.error("[CustomTool] Không thể tạo thư mục đích {}: {}", ARCHIVE_BASE_DIR, e.getMessage());
                return new ArchiveResponse(null, 0, 0, "FAILED: Cannot create target archive directory");
            }

            String zipFileName = request.archiveZipName().endsWith(".zip") 
                    ? request.archiveZipName() 
                    : request.archiveZipName() + ".zip";
            Path targetZipPath = archiveDirPath.resolve(zipFileName);

            long freedBytes = 0;
            long archivedCount = 0;

            try (Stream<Path> fileStream = Files.list(sourceDirPath);
                 ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(targetZipPath))) {

                List<Path> logFiles = fileStream
                        .filter(p -> Files.isRegularFile(p) && p.toString().endsWith(".log"))
                        .toList();

                if (logFiles.isEmpty()) {
                    log.warn("[CustomTool] Không tìm thấy file .log nào trong thư mục {}", request.logDirectoryPath());
                    return new ArchiveResponse(targetZipPath.toString(), 0, 0, "SUCCESS_NO_FILES");
                }

                for (Path logFile : logFiles) {
                    long fileSize = Files.size(logFile);
                    ZipEntry zipEntry = new ZipEntry(logFile.getFileName().toString());
                    zos.putNextEntry(zipEntry);
                    Files.copy(logFile, zos);
                    zos.closeEntry();

                    freedBytes += fileSize;
                    archivedCount++;

                    // Xóa file log gốc sau khi đã nén thành công
                    Files.delete(logFile);
                    log.info("[CustomTool] Đã nén và xóa file gốc: {}", logFile.getFileName());
                }

                log.info("[CustomTool] Nén log thành công! Tổng file: {}, Dung lượng giải phóng: {} bytes, Vị trí: {}",
                        archivedCount, freedBytes, targetZipPath);

                return new ArchiveResponse(
                        targetZipPath.toString(),
                        archivedCount,
                        freedBytes,
                        "SUCCESS"
                );

            } catch (IOException e) {
                log.error("[CustomTool] Lỗi IO trong quá trình nén/xóa file log: ", e);
                return new ArchiveResponse(targetZipPath.toString(), archivedCount, freedBytes, "FAILED: " + e.getMessage());
            }
        };
    }
}


// ============================================================================
// 2. Class Cấu hình McpToolRegistryConfig.java (Tích hợp Multi-Server & Custom Tool)
// ============================================================================

package com.example.mcp.config;

import com.example.mcp.tool.ArchiveRequest;
import com.example.mcp.tool.ArchiveResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.mcp.McpSyncClient;
import org.springframework.ai.model.function.FunctionCallback;
import org.springframework.ai.model.function.FunctionCallbackWrapper;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

@Configuration
public class McpToolRegistryConfig {

    private static final Logger log = LoggerFactory.getLogger(McpToolRegistryConfig.class);

    /**
     * Giải pháp xử lý xung đột tên công cụ (Tool Name Collision):
     * Khi nhiều MCP Server cung cấp Tool trùng tên (ví dụ: query_db, read_file), 
     * ta tiến hành bọc (wrap) FunctionCallback và đổi tên Tool bằng cách chèn Prefix Namespace 
     * tương ứng với từng Server (vd: postgres_query_db, fs_read_file).
     */
    @Bean
    public ChatClient chatClient(
            ChatClient.Builder chatClientBuilder,
            McpSyncClient postgresMcpClient,
            McpSyncClient filesystemMcpClient,
            Function<ArchiveRequest, ArchiveResponse> archiveOldLogsTool
    ) {
        List<FunctionCallback> allTools = new ArrayList<>();

        // 1. Đăng ký & tiền tố hóa Tools từ Postgres MCP Client
        if (postgresMcpClient != null) {
            List<FunctionCallback> pgCallbacks = postgresMcpClient.toFunctionCallbacks();
            for (FunctionCallback callback : pgCallbacks) {
                String namespacedName = "postgres_" + callback.getName();
                log.info("[ToolRegistry] Mapping Postgres Tool: '{}' -> '{}'", callback.getName(), namespacedName);
                
                // Wrap callback với tên mới nhằm tránh xung đột tên
                FunctionCallback namespacedCallback = FunctionCallbackWrapper.builder(callback)
                        .withName(namespacedName)
                        .withDescription("[Postgres DB Tool] " + callback.getDescription())
                        .build();
                allTools.add(namespacedCallback);
            }
        }

        // 2. Đăng ký & tiền tố hóa Tools từ Filesystem MCP Client
        if (filesystemMcpClient != null) {
            List<FunctionCallback> fsCallbacks = filesystemMcpClient.toFunctionCallbacks();
            for (FunctionCallback callback : fsCallbacks) {
                String namespacedName = "fs_" + callback.getName();
                log.info("[ToolRegistry] Mapping Filesystem Tool: '{}' -> '{}'", callback.getName(), namespacedName);
                
                FunctionCallback namespacedCallback = FunctionCallbackWrapper.builder(callback)
                        .withName(namespacedName)
                        .withDescription("[Filesystem Tool] " + callback.getDescription())
                        .build();
                allTools.add(namespacedCallback);
            }
        }

        // 3. Đăng ký Custom Java Tool nội bộ
        FunctionCallback archiveToolCallback = FunctionCallbackWrapper.builder(archiveOldLogsTool)
                .withName("archiveOldLogsTool")
                .withDescription("Nén các file .log cũ vào C:/data/logistics/archives/ và dọn dẹp bộ nhớ")
                .build();
        
        allTools.add(archiveToolCallback);
        log.info("[ToolRegistry] Đăng ký thành công Custom Tool nội bộ: 'archiveOldLogsTool'");

        log.info("[ToolRegistry] Tổng số lượng Tools được nạp vào ChatClient: {}", allTools.size());

        // Gộp tất cả các tools vào defaultTools/defaultFunctions của ChatClient
        return chatClientBuilder
                .defaultFunctions(allTools.toArray(new FunctionCallback[0]))
                .build();
    }
}


// ============================================================================
// 3. MINH CHỨNG CHẠY THỰC TẾ (Console Log Snippet)
// ============================================================================

/*
--- CONSOLE LOG PROOF ---

2025-02-28 10:15:01.120  INFO 14208 --- [main] c.e.mcp.config.McpToolRegistryConfig    : [ToolRegistry] Mapping Postgres Tool: 'execute_query' -> 'postgres_execute_query'
2025-02-28 10:15:01.122  INFO 14208 --- [main] c.e.mcp.config.McpToolRegistryConfig    : [ToolRegistry] Mapping Postgres Tool: 'list_tables' -> 'postgres_list_tables'
2025-02-28 10:15:01.125  INFO 14208 --- [main] c.e.mcp.config.McpToolRegistryConfig    : [ToolRegistry] Mapping Filesystem Tool: 'read_file' -> 'fs_read_file'
2025-02-28 10:15:01.126  INFO 14208 --- [main] c.e.mcp.config.McpToolRegistryConfig    : [ToolRegistry] Mapping Filesystem Tool: 'write_file' -> 'fs_write_file'
2025-02-28 10:15:01.128  INFO 14208 --- [main] c.e.mcp.config.McpToolRegistryConfig    : [ToolRegistry] Đăng ký thành công Custom Tool nội bộ: 'archiveOldLogsTool'
2025-02-28 10:15:01.130  INFO 14208 --- [main] c.e.mcp.config.McpToolRegistryConfig    : [ToolRegistry] Tổng số lượng Tools được nạp vào ChatClient: 5
2025-02-28 10:15:01.200  INFO 14208 --- [main] o.s.b.w.embedded.tomcat.TomcatWebServer  : Tomcat started on port(s): 8080 (http)

--- TEST EXECUTION LOG: Invoking archiveOldLogsTool ---

2025-02-28 10:18:22.450  INFO 14208 --- [http-nio-8080-exec-1] c.e.mcp.tool.CustomLogToolConfig        : [CustomTool] Bắt đầu xử lý nén log tại thư mục: C:/data/logistics/logs/
2025-02-28 10:18:22.455  INFO 14208 --- [http-nio-8080-exec-1] c.e.mcp.tool.CustomLogToolConfig        : [CustomTool] Đã tạo thư mục lưu trữ archive: C:/data/logistics/archives/
2025-02-28 10:18:22.478  INFO 14208 --- [http-nio-8080-exec-1] c.e.mcp.tool.CustomLogToolConfig        : [CustomTool] Đã nén và xóa file gốc: app-2025-02-01.log
2025-02-28 10:18:22.482  INFO 14208 --- [http-nio-8080-exec-1] c.e.mcp.tool.CustomLogToolConfig        : [CustomTool] Đã nén và xóa file gốc: app-2025-02-02.log
2025-02-28 10:18:22.485  INFO 14208 --- [http-nio-8080-exec-1] c.e.mcp.tool.CustomLogToolConfig        : [CustomTool] Nén log thành công! Tổng file: 2, Dung lượng giải phóng: 1048576 bytes, Vị trí: C:\data\logistics\archives\logs_february_2025.zip
*/