package com.homeease.backend.service;

import com.homeease.backend.exception.BadRequestException;
import com.homeease.backend.exception.ResourceNotFoundException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;
import software.amazon.awssdk.core.ResponseBytes;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Authoritative Storage Service (S3-compatible + local dev vault).
 *
 * Security invariants:
 * - Never fabricates fake URLs when storage fails.
 * - Worker KYC documents (PAN, Aadhaar) are ALWAYS private and served exclusively through
 *   authenticated, owner/admin-authorized backend endpoints — never public bucket URLs.
 */
@Service
public class StorageService {

    private static final Logger logger = LoggerFactory.getLogger(StorageService.class);
    private static final long MAX_FILE_BYTES = 10L * 1024L * 1024L;
    private static final Set<String> ALLOWED_KYC_EXTENSIONS = Set.of(".jpg", ".jpeg", ".png", ".webp", ".pdf");
    private static final Set<String> ALLOWED_IMAGE_EXTENSIONS = Set.of(".jpg", ".jpeg", ".png", ".webp", ".gif");
    private static final Pattern SAFE_STORED_FILENAME = Pattern.compile("^[a-fA-F0-9\\-]{36}\\.(jpg|jpeg|png|webp|pdf|gif)$");

    public record StoredDocumentPayload(byte[] bytes, String contentType, String fileName) {
    }

    private final S3Client s3Client;

    @Autowired(required = false)
    private Environment environment;

    @Value("${supabase.storage.public-url:}")
    private String publicUrl;

    @Value("${supabase.storage.access-key:}")
    private String accessKey;

    @Value("${supabase.storage.buckets.services:homeease-services}")
    private String servicesBucket = "homeease-services";

    @Value("${supabase.storage.buckets.sub-services:homeease-sub-services}")
    private String subServicesBucket = "homeease-sub-services";

    @Value("${supabase.storage.buckets.banners:homeease-banners}")
    private String bannersBucket = "homeease-banners";

    @Value("${supabase.storage.buckets.worker-kyc:homeease-worker-kyc}")
    private String workerKycBucket = "homeease-worker-kyc";

    @Value("${supabase.storage.buckets.worker-profile:homeease-worker-profile}")
    private String workerProfileBucket = "homeease-worker-profile";

    @Value("${homeease.storage.private-dir:${java.io.tmpdir}/homeease-private-kyc}")
    private String privateStorageDir = System.getProperty("java.io.tmpdir") + "/homeease-private-kyc";

    @Value("${homeease.storage.local-assets-dir:${java.io.tmpdir}/homeease-local-assets}")
    private String localAssetsDir = System.getProperty("java.io.tmpdir") + "/homeease-local-assets";

    public StorageService(S3Client s3Client) {
        this.s3Client = s3Client;
    }

    public String uploadServiceImage(MultipartFile file) {
        return uploadAssetFile(servicesBucket, "service-images", file);
    }

    public String uploadSubServiceImage(MultipartFile file) {
        return uploadAssetFile(subServicesBucket, "sub-service-images", file);
    }

    public String uploadExploreServiceImage(MultipartFile file) {
        return uploadAssetFile(servicesBucket, "explore-service-images", file);
    }

    public String uploadBannerImage(MultipartFile file) {
        return uploadAssetFile(bannersBucket, "banner-images", file);
    }

    public String uploadWorkerPanDoc(UUID workerId, MultipartFile file) {
        return uploadPrivateKycDoc(workerId, "pan", file);
    }

    public String uploadWorkerAadhaarDoc(UUID workerId, MultipartFile file) {
        return uploadPrivateKycDoc(workerId, "aadhaar", file);
    }

    public String uploadWorkerProfilePhoto(UUID workerId, MultipartFile file) {
        if (workerId == null) {
            throw new BadRequestException("Worker ID is required for profile photo upload.");
        }
        return uploadAssetFile(workerProfileBucket, "profile/" + workerId, file);
    }

    public String uploadJobProofPhoto(UUID bookingId, String type, MultipartFile file) {
        if (bookingId == null) {
            throw new BadRequestException("Booking ID is required for job proof upload.");
        }
        String safeType = (type != null && type.matches("^[a-zA-Z0-9_-]{1,32}$")) ? type.toLowerCase(Locale.ROOT) : "completion";
        String folder = "job-proofs/" + bookingId + "/" + safeType;
        return uploadAssetFile(servicesBucket, folder, file);
    }

    public void deleteFile(String bucketName, String filePath) {
        if (isS3Configured()) {
            try {
                s3Client.deleteObject(DeleteObjectRequest.builder()
                        .bucket(bucketName)
                        .key(filePath)
                        .build());
                logger.info("Deleted file from bucket '{}': {}", bucketName, filePath);
            } catch (Exception e) {
                logger.error("Failed to delete file from bucket '{}': {}", bucketName, e.getMessage());
            }
        }
    }

    public StoredDocumentPayload readPrivateKycDocument(UUID workerId, String docType, String fileName) {
        if (workerId == null || docType == null || fileName == null) {
            throw new BadRequestException("Invalid KYC document parameters.");
        }
        String cleanDocType = docType.trim().toLowerCase(Locale.ROOT);
        if (!"pan".equals(cleanDocType) && !"aadhaar".equals(cleanDocType)) {
            throw new BadRequestException("Unsupported KYC document type.");
        }
        if (!SAFE_STORED_FILENAME.matcher(fileName).matches()) {
            throw new BadRequestException("Invalid KYC document identifier.");
        }

        String objectKey = cleanDocType + "/" + workerId + "/" + fileName;
        String contentType = resolveContentTypeFromFileName(fileName);

        if (isS3Configured()) {
            try {
                ResponseBytes<GetObjectResponse> obj = s3Client.getObjectAsBytes(GetObjectRequest.builder()
                        .bucket(workerKycBucket)
                        .key(objectKey)
                        .build());
                String s3ContentType = obj.response().contentType();
                return new StoredDocumentPayload(
                        obj.asByteArray(),
                        (s3ContentType != null && !s3ContentType.isBlank()) ? s3ContentType : contentType,
                        fileName);
            } catch (Exception e) {
                throw new ResourceNotFoundException("KYC document not found.");
            }
        }

        Path baseDir = Path.of(privateStorageDir).toAbsolutePath().normalize();
        Path target = baseDir.resolve(cleanDocType).resolve(workerId.toString()).resolve(fileName).normalize();
        if (!target.startsWith(baseDir) || !Files.isRegularFile(target)) {
            throw new ResourceNotFoundException("KYC document not found.");
        }
        try {
            return new StoredDocumentPayload(Files.readAllBytes(target), contentType, fileName);
        } catch (IOException e) {
            throw new IllegalStateException("Unable to read private KYC document.", e);
        }
    }

    public StoredDocumentPayload readLocalPublicAsset(String relativeKey) {
        if (relativeKey == null || relativeKey.isBlank() || relativeKey.contains("..")) {
            throw new BadRequestException("Invalid asset path.");
        }
        Path baseDir = Path.of(localAssetsDir).toAbsolutePath().normalize();
        Path target = baseDir.resolve(relativeKey).normalize();
        if (!target.startsWith(baseDir) || !Files.isRegularFile(target)) {
            throw new ResourceNotFoundException("Asset not found.");
        }
        String fileName = target.getFileName().toString();
        try {
            return new StoredDocumentPayload(Files.readAllBytes(target), resolveContentTypeFromFileName(fileName), fileName);
        } catch (IOException e) {
            throw new IllegalStateException("Unable to read uploaded asset.", e);
        }
    }

    private String uploadPrivateKycDoc(UUID workerId, String docType, MultipartFile file) {
        if (workerId == null) {
            throw new BadRequestException("Worker ID is required for KYC document upload.");
        }
        byte[] bytes = validateAndExtractBytes(file, ALLOWED_KYC_EXTENSIONS);
        String ext = resolveSafeExtension(file, ALLOWED_KYC_EXTENSIONS, ".jpg");
        String storedFileName = UUID.randomUUID() + ext;
        String objectKey = docType + "/" + workerId + "/" + storedFileName;
        String contentType = resolveContentType(file.getContentType(), ext);

        if (isS3Configured()) {
            try {
                PutObjectRequest putRequest = PutObjectRequest.builder()
                        .bucket(workerKycBucket)
                        .key(objectKey)
                        .contentType(contentType)
                        .build();
                s3Client.putObject(putRequest, RequestBody.fromBytes(bytes));
                logger.info("Uploaded private KYC {} document for worker {}", docType, workerId);
            } catch (Exception e) {
                logger.error("Private KYC S3 upload failed for worker {}: {}", workerId, e.getMessage());
                throw new IllegalStateException("Document storage service failed to persist KYC file.", e);
            }
        } else {
            if (isProductionProfile()) {
                throw new IllegalStateException("Private KYC object storage is not configured in production.");
            }
            Path baseDir = Path.of(privateStorageDir).toAbsolutePath().normalize();
            Path target = baseDir.resolve(docType).resolve(workerId.toString()).resolve(storedFileName).normalize();
            if (!target.startsWith(baseDir)) {
                throw new BadRequestException("Invalid storage path.");
            }
            try {
                Files.createDirectories(target.getParent());
                Files.write(target, bytes, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
            } catch (IOException e) {
                throw new IllegalStateException("Failed to persist private KYC document locally.", e);
            }
        }

        // Always return an authenticated, owner/admin-gated backend URL — NEVER a world-readable bucket URL
        return "/api/v1/upload/worker-kyc/files/" + workerId + "/" + docType + "/" + storedFileName;
    }

    private String uploadAssetFile(String bucketName, String folder, MultipartFile file) {
        byte[] bytes = validateAndExtractBytes(file, ALLOWED_IMAGE_EXTENSIONS);
        String ext = resolveSafeExtension(file, ALLOWED_IMAGE_EXTENSIONS, ".jpg");
        String storedFileName = UUID.randomUUID() + ext;
        String objectKey = folder + "/" + storedFileName;
        String contentType = resolveContentType(file.getContentType(), ext);

        if (isS3Configured()) {
            try {
                PutObjectRequest putRequest = PutObjectRequest.builder()
                        .bucket(bucketName)
                        .key(objectKey)
                        .contentType(contentType)
                        .build();
                s3Client.putObject(putRequest, RequestBody.fromBytes(bytes));
                String fileUrl = publicUrl + "/" + bucketName + "/" + objectKey;
                logger.info("Uploaded asset to bucket '{}': {}", bucketName, objectKey);
                return fileUrl;
            } catch (Exception e) {
                logger.error("Failed to upload file to bucket '{}': {}", bucketName, e.getMessage());
                throw new IllegalStateException("Asset storage upload failed.", e);
            }
        }

        if (isProductionProfile()) {
            throw new IllegalStateException("Object storage is not configured in production.");
        }

        Path baseDir = Path.of(localAssetsDir).toAbsolutePath().normalize();
        Path target = baseDir.resolve(bucketName).resolve(objectKey).normalize();
        if (!target.startsWith(baseDir)) {
            throw new BadRequestException("Invalid asset path.");
        }
        try {
            Files.createDirectories(target.getParent());
            Files.write(target, bytes, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
        } catch (IOException e) {
            throw new IllegalStateException("Failed to persist uploaded asset locally.", e);
        }
        return "/api/v1/upload/assets/" + bucketName + "/" + objectKey;
    }

    private boolean isS3Configured() {
        return s3Client != null
                && accessKey != null
                && !accessKey.isBlank()
                && !"your-access-key".equalsIgnoreCase(accessKey.trim());
    }

    private boolean isProductionProfile() {
        return environment != null && environment.acceptsProfiles(Profiles.of("prod", "production"));
    }

    private static byte[] validateAndExtractBytes(MultipartFile file, Set<String> allowedExtensions) {
        if (file == null || file.isEmpty()) {
            throw new BadRequestException("Uploaded file cannot be empty.");
        }
        if (file.getSize() > MAX_FILE_BYTES) {
            throw new BadRequestException("Uploaded file exceeds the 10MB limit.");
        }
        resolveSafeExtension(file, allowedExtensions, null);
        try {
            byte[] bytes = file.getBytes();
            if (bytes.length == 0) {
                throw new BadRequestException("Uploaded file contains 0 bytes.");
            }
            return bytes;
        } catch (IOException e) {
            throw new BadRequestException("Could not read uploaded file contents.");
        }
    }

    private static String resolveSafeExtension(MultipartFile file, Set<String> allowedExtensions, String fallbackExt) {
        String name = file.getOriginalFilename();
        if (name != null) {
            int dot = name.lastIndexOf('.');
            if (dot >= 0) {
                String ext = name.substring(dot).trim().toLowerCase(Locale.ROOT);
                if (allowedExtensions.contains(ext)) {
                    return ext;
                }
                throw new BadRequestException("Unsupported file extension '" + ext + "'. Allowed: " + allowedExtensions);
            }
        }
        String ct = file.getContentType() != null ? file.getContentType().toLowerCase(Locale.ROOT) : "";
        if (ct.contains("pdf") && allowedExtensions.contains(".pdf")) return ".pdf";
        if (ct.contains("png") && allowedExtensions.contains(".png")) return ".png";
        if (ct.contains("webp") && allowedExtensions.contains(".webp")) return ".webp";
        if ((ct.contains("jpeg") || ct.contains("jpg")) && allowedExtensions.contains(".jpg")) return ".jpg";
        if (fallbackExt != null) return fallbackExt;
        throw new BadRequestException("Unsupported file type '" + ct + "'. Allowed: " + allowedExtensions);
    }

    private static String resolveContentType(String rawContentType, String ext) {
        if (rawContentType != null && !rawContentType.isBlank() && !rawContentType.contains("octet-stream")) {
            return rawContentType;
        }
        return resolveContentTypeFromFileName("file" + ext);
    }

    private static String resolveContentTypeFromFileName(String fileName) {
        String lower = fileName.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".pdf")) return "application/pdf";
        if (lower.endsWith(".png")) return "image/png";
        if (lower.endsWith(".webp")) return "image/webp";
        if (lower.endsWith(".gif")) return "image/gif";
        return "image/jpeg";
    }

    public String getServicesBucket() { return servicesBucket; }
    public String getSubServicesBucket() { return subServicesBucket; }
    public String getBannersBucket() { return bannersBucket; }
    public String getWorkerKycBucket() { return workerKycBucket; }
    public String getWorkerProfileBucket() { return workerProfileBucket; }
}
