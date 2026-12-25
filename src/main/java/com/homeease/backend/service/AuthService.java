package com.homeease.backend.service;

import com.homeease.backend.dto.AuthDto.*;
import com.homeease.backend.exception.InvalidOtpException;
import com.homeease.backend.model.entity.User;
import com.homeease.backend.model.entity.Worker;
import com.homeease.backend.model.enums.UserRole;
import com.homeease.backend.repository.UserRepository;
import com.homeease.backend.repository.WorkerRepository;
import com.homeease.backend.security.JwtService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.util.Optional;
import java.util.UUID;

@Service
public class AuthService {

    private static final Logger logger = LoggerFactory.getLogger(AuthService.class);

    private final UserRepository userRepository;
    private final WorkerRepository workerRepository;
    private final JwtService jwtService;
    private final RedisTemplate<String, String> redisTemplate;
    private final Environment environment;

    @Value("${homeease.admin.password:AdminPassword123!}")
    private String adminPassword;

    @org.springframework.beans.factory.annotation.Autowired
    public AuthService(UserRepository userRepository,
                       WorkerRepository workerRepository,
                       JwtService jwtService,
                       RedisTemplate<String, String> redisTemplate,
                       Environment environment) {
        this(userRepository, workerRepository, jwtService, redisTemplate, environment,
                java.net.http.HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(4)).build());
    }

    // Package-private constructor for deterministic provider tests; no real SMS in CI.
    AuthService(UserRepository userRepository, WorkerRepository workerRepository,
                JwtService jwtService, RedisTemplate<String, String> redisTemplate,
                Environment environment, java.net.http.HttpClient otpHttp) {
        this.otpHttp = java.util.Objects.requireNonNull(otpHttp);
        this.userRepository = userRepository;
        this.workerRepository = workerRepository;
        this.jwtService = jwtService;
        this.redisTemplate = redisTemplate;
        this.environment = environment;
    }

    /**
     * Normalizes phone number: strips non-digit characters except +,
     * defaults 10-digit Indian numbers to +91.
     */
    public String normalizePhone(String raw) {
        if (raw == null) return "";
        String cleaned = raw.replaceAll("[^0-9+]", "").trim();
        if (!cleaned.startsWith("+") && cleaned.length() == 10) {
            cleaned = "+91" + cleaned;
        }
        return cleaned;
    }

    private Optional<User> findUserByPhoneFlexible(String phone) {
        String normalized = normalizePhone(phone);
        Optional<User> u = userRepository.findByPhoneNumber(normalized);
        if (u.isPresent()) return u;

        // Try without country code if 10 digits
        if (normalized.startsWith("+91") && normalized.length() > 3) {
            String plain10 = normalized.substring(3);
            Optional<User> alt = userRepository.findByPhoneNumber(plain10);
            if (alt.isPresent()) return alt;
        }
        return Optional.empty();
    }

    public static final class OtpApiException extends RuntimeException {
        private final int status;
        private final String code;
        public OtpApiException(int status, String code, String message) {
            super(message);
            this.status = status;
            this.code = code;
        }
        public int getStatus() { return status; }
        public String getCode() { return code; }
    }

    private final java.net.http.HttpClient otpHttp;
    private final com.fasterxml.jackson.databind.ObjectMapper otpJson = new com.fasterxml.jackson.databind.ObjectMapper();

    private boolean isLocalOrDevProfile() {
        return environment != null && environment.acceptsProfiles(Profiles.of("dev", "test", "local"));
    }

    private boolean isAllowedLocalTestOtp(String phone, String code) {
        if (!isLocalOrDevProfile()
                || environment.acceptsProfiles(Profiles.of("prod", "production"))
                || !"123456".equals(code)) {
            return false;
        }
        String configuredPhones = environment.getProperty("homeease.auth.test-otp-phone", "");
        if (configuredPhones.isBlank()) {
            return false;
        }
        for (String candidate : configuredPhones.split(",")) {
            String trimmed = candidate.trim();
            if (!trimmed.isEmpty() && phone.equals(normalizePhone(trimmed))) {
                return true;
            }
        }
        return false;
    }

    private String otpPhone(String raw) {
        String phone = normalizePhone(raw);
        if (!phone.matches("\\+91[6-9][0-9]{9}")) {
            throw new IllegalArgumentException("Enter a valid Indian mobile number.");
        }
        return phone;
    }

    private OtpApiException otpUnavailable() {
        return new OtpApiException(503, "OTP_UNAVAILABLE", "OTP service is temporarily unavailable. Please try again later.");
    }

    private static String encodeOtpField(String value) {
        return java.net.URLEncoder.encode(value, java.nio.charset.StandardCharsets.UTF_8);
    }

    // Verify owns delivery, expiry, attempt limits and single-use approval.
    // Credentials stay on the backend; never log request or response bodies.
    private com.fasterxml.jackson.databind.JsonNode callVerify(String operation, String form) {
        String account = environment.getProperty("TWILIO_ACCOUNT_SID", "");
        String token = environment.getProperty("TWILIO_AUTH_TOKEN", "");
        String service = environment.getProperty("TWILIO_VERIFY_SERVICE_SID", "");
        if (!account.matches("AC[0-9a-fA-F]{32}") || token.isBlank() || !service.matches("VA[0-9a-fA-F]{32}")) {
            logger.warn("OTP provider credentials missing or invalid.");
            throw otpUnavailable();
        }
        String auth = java.util.Base64.getEncoder().encodeToString(
                (account + ":" + token).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        java.net.http.HttpRequest request = java.net.http.HttpRequest.newBuilder(
                java.net.URI.create("https://verify.twilio.com/v2/Services/" + service + "/" + operation))
                .timeout(Duration.ofSeconds(8))
                .header("Authorization", "Basic " + auth)
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(java.net.http.HttpRequest.BodyPublishers.ofString(form)).build();
        try {
            java.net.http.HttpResponse<String> response = otpHttp.send(request,
                    java.net.http.HttpResponse.BodyHandlers.ofString());
            int status = response.statusCode();
            if (status == 429) {
                throw new OtpApiException(429, "OTP_RATE_LIMITED", "Too many OTP requests. Please try again later.");
            }
            if (status == 404 && "VerificationCheck".equals(operation)) {
                throw new InvalidOtpException("INVALID_OTP: The OTP code is invalid or has expired.");
            }
            if (status < 200 || status >= 300) {
                logger.warn("OTP provider operation {} failed with HTTP {}", operation, status);
                throw otpUnavailable();
            }
            com.fasterxml.jackson.databind.JsonNode result = otpJson.readTree(response.body());
            if (result == null || !result.isObject()) throw otpUnavailable();
            return result;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw otpUnavailable();
        } catch (java.io.IOException e) {
            logger.warn("OTP provider request failed: {}", e.getClass().getSimpleName());
            throw otpUnavailable();
        }
    }

    public SendOtpResponse sendOtp(SendOtpRequest request) {
        String phone = otpPhone(request.getPhoneNumber());
        boolean localTest = isAllowedLocalTestOtp(phone, "123456");
        String rateLimitKey = "auth:otp:ratelimit:" + phone;
        try {
            Long attempts = redisTemplate.opsForValue().increment(rateLimitKey);
            if (attempts != null && attempts == 1) {
                if (!Boolean.TRUE.equals(redisTemplate.expire(rateLimitKey, Duration.ofMinutes(10))) && !localTest) {
                    throw otpUnavailable();
                }
            }
            if (attempts != null && attempts > 5) {
                throw new OtpApiException(429, "OTP_RATE_LIMITED", "Too many OTP requests. Please wait 10 minutes before requesting again.");
            }
            if (attempts == null && !localTest) throw otpUnavailable();
        } catch (OtpApiException ex) {
            throw ex;
        } catch (Exception e) {
            logger.warn("OTP rate limiter unavailable: {}", e.getClass().getSimpleName());
            if (!localTest) throw otpUnavailable();
        }

        boolean userExists = findUserByPhoneFlexible(phone).isPresent();
        String otpId;
        if (localTest) {
            otpId = "test_" + UUID.randomUUID();
        } else {
            com.fasterxml.jackson.databind.JsonNode result = callVerify("Verifications",
                    "To=" + encodeOtpField(phone) + "&Channel=sms");
            otpId = result.path("sid").asText("");
            if (!"pending".equals(result.path("status").asText()) || otpId.isBlank()) {
                throw otpUnavailable();
            }
        }
        return SendOtpResponse.builder()
                .status("SUCCESS")
                .message("OTP request accepted.")
                .otpId(otpId)
                .data(SendOtpData.builder().isNewUser(!userExists).userExists(userExists).build())
                .build();
    }

    @Transactional
    public AuthTokenResponse verifyOtp(VerifyOtpRequest request) {
        String phone = otpPhone(request.getPhoneNumber());
        String code = request.getOtpCode() != null ? request.getOtpCode().trim() : "";
        if (!code.matches("[0-9]{6}")) {
            throw new InvalidOtpException("INVALID_OTP: The OTP code is invalid or has expired.");
        }
        if (!isAllowedLocalTestOtp(phone, code)) {
            com.fasterxml.jackson.databind.JsonNode result = callVerify("VerificationCheck",
                    "To=" + encodeOtpField(phone) + "&Code=" + encodeOtpField(code));
            if (!"approved".equals(result.path("status").asText())
                    || !phone.equals(result.path("to").asText())) {
                throw new InvalidOtpException("INVALID_OTP: The OTP code is invalid or has expired.");
            }
        }

        return completeVerifiedPhone(phone);
    }

    /** Only call after a trusted OTP provider has consumed an approved challenge. */
    @Transactional
    public AuthTokenResponse completeVerifiedPhone(String verifiedPhone) {
        String phone = otpPhone(verifiedPhone);
        Optional<User> existingUserOpt = findUserByPhoneFlexible(phone);

        if (existingUserOpt.isEmpty()) {
            // NEW USER (Not in DB):
            // Create user record with default CUSTOMER role so they have a valid persistent userId and cryptographic JWT token
            User newUser = User.builder()
                    .phoneNumber(phone)
                    .fullName("") // Will be filled in registration step
                    .role(UserRole.CUSTOMER)
                    .build();
            User saved = userRepository.save(newUser);
            String token = jwtService.generateToken(saved);

            return AuthTokenResponse.builder()
                    .token(token)
                    .userId(saved.getUserId().toString())
                    .phoneNumber(phone)
                    .role(UserRole.CUSTOMER)
                    .isNewUser(true)
                    .userExists(false)
                    .isRegistered(false)
                    .isKycCompleted(false)
                    .isVerified(false)
                    .build();
        }

        // EXISTING USER (Already in DB):
        User user = existingUserOpt.get();
        if (user.getRole() == UserRole.ADMIN) throw new SecurityException("Account cannot use mobile OTP.");
        String token = jwtService.generateToken(user);

        boolean isRegistered = user.getFullName() != null && !user.getFullName().trim().isEmpty();
        boolean isKycCompleted = false;
        boolean isVerified = false;

        Optional<Worker> workerOpt = workerRepository.findByUser_UserId(user.getUserId());
        if (workerOpt.isPresent()) {
            Worker worker = workerOpt.get();
            isVerified = Boolean.TRUE.equals(worker.getIsVerified());
            String status = worker.getKycStatus() != null ? worker.getKycStatus().toUpperCase() : "NOT_UPLOADED";
            isKycCompleted = "APPROVED".equals(status) || "PENDING".equals(status) ||
                    (worker.getPanDocUrl() != null && !worker.getPanDocUrl().isBlank() &&
                     worker.getAadhaarDocUrl() != null && !worker.getAadhaarDocUrl().isBlank());
        }

        return AuthTokenResponse.builder()
                .token(token)
                .userId(user.getUserId().toString())
                .fullName(user.getFullName())
                .phoneNumber(user.getPhoneNumber())
                .email(user.getEmail())
                .role(user.getRole())
                .isNewUser(false)
                .userExists(true)
                .isRegistered(isRegistered)
                .isKycCompleted(isKycCompleted)
                .isVerified(isVerified)
                .build();
    }

    /**
     * POST /api/v1/users/register
     * Registers worker or customer account info (full name, email, role).
     *
     * <p>Security: Only WORKER or CUSTOMER roles are accepted from the client.
     * The ADMIN role can never be self-assigned through this endpoint.
     * User identity is resolved strictly from the verified JWT in the Authorization header.
     */
    @Transactional
    public User registerUser(RegisterUserRequest request, String authHeader) {
        if (authHeader == null || !authHeader.startsWith("Bearer ")) {
            throw new SecurityException("Verified phone session required.");
        }
        var claims = jwtService.validateAndExtractClaims(authHeader);
        UUID verifiedUserId = jwtService.extractUserId(authHeader);
        if (claims == null || verifiedUserId == null || claims.get(JwtService.BOOKING_SCOPE_CLAIM) != null
                || (request.getUserId() != null && !verifiedUserId.equals(request.getUserId()))) {
            throw new SecurityException("Verified phone session required.");
        }
        User user = userRepository.findById(verifiedUserId)
                .orElseThrow(() -> new SecurityException("Verified phone session required."));
        String verifiedPhone = normalizePhone(user.getPhoneNumber());
        if (!verifiedPhone.matches("\\+91[6-9][0-9]{9}") || user.getRole() == UserRole.ADMIN
                || (request.getPhoneNumber() != null && !request.getPhoneNumber().isBlank()
                    && !verifiedPhone.equals(normalizePhone(request.getPhoneNumber())))) {
            throw new SecurityException("Verified phone session required.");
        }
        UserRole targetRole = request.getRole() != null ? request.getRole() : UserRole.WORKER;
        if (targetRole != UserRole.CUSTOMER && targetRole != UserRole.WORKER) {
            throw new SecurityException("Invalid mobile account role.");
        }
        if (user.getRole() == UserRole.WORKER && targetRole != UserRole.WORKER) {
            throw new SecurityException("Existing worker role cannot be changed by registration.");
        }
        user.setFullName(request.getFullName().trim());
        if (request.getEmail() != null && !request.getEmail().isBlank()) {
            user.setEmail(request.getEmail().trim());
        }
        user.setRole(targetRole);

        user = userRepository.save(user);

        // If registered as WORKER, initialize or sync base Worker profile fields
        if (user.getRole() == UserRole.WORKER) {
            final User finalUser = user;
            Worker worker = workerRepository.findByUser_UserId(user.getUserId()).orElseGet(() ->
                    Worker.builder()
                            .user(finalUser)
                            .isVerified(false)
                            .isOnline(false)
                            .kycStatus("NOT_UPLOADED")
                            .build());
            boolean dirty = worker.getWorkerId() == null;
            if (request.getGender() != null && !request.getGender().isBlank()) {
                worker.setGender(ServiceQualificationPolicy.normalizeGender(request.getGender()));
                dirty = true;
            }
            if (request.getDob() != null) {
                worker.setDob(ServiceQualificationPolicy.validateAdultDob(request.getDob()));
                dirty = true;
            }
            if (request.getAddress() != null && !request.getAddress().isBlank()) {
                worker.setAddress(request.getAddress().trim());
                dirty = true;
            }
            if (request.getExperienceYears() != null) {
                worker.setExperienceYears(ServiceQualificationPolicy.normalizeExperienceYears(request.getExperienceYears()));
                dirty = true;
            }
            if (dirty) {
                workerRepository.save(worker);
            }
        }

        return user;
    }

    /**
     * Firebase token authentication — STUB.
     * This method returns a fixed test user and must NEVER be called in production.
     * It is kept for Firebase SDK integration reference only.
     * The endpoint must be disabled (not registered) in production profiles.
     * @deprecated Use OTP-based login instead.
     */
    @Transactional
    @Deprecated
    public AuthTokenResponse authenticateFirebaseToken(FirebaseLoginRequest request) {
        boolean isDevOrTest = environment != null && environment.acceptsProfiles(Profiles.of("dev", "test", "local"));
        if (!isDevOrTest) {
            throw new SecurityException("Firebase stub authentication is not available in production. Use OTP login.");
        }
        // Stub only used in dev/test for Firebase SDK integration testing
        String phoneNumber = "+919999999999";
        String email = "testuser@homeease.com";
        String name = "HomeEase Test User";

        User user = userRepository.findByPhoneNumber(phoneNumber)
                .orElseGet(() -> {
                    User newUser = User.builder()
                            .fullName(name)
                            .phoneNumber(phoneNumber)
                            .email(email)
                            .role(UserRole.CUSTOMER)
                            .build();
                    return userRepository.save(newUser);
                });

        return buildResponse(user, jwtService.generateToken(user));
    }

    public AuthTokenResponse authenticateAdmin(AdminLoginRequest request) {
        if (request.getPassword() == null || !request.getPassword().equals(adminPassword)) {
            throw new SecurityException("Invalid admin credentials");
        }

        User admin = userRepository.findByEmail(request.getEmail())
                .filter(u -> u.getRole() == UserRole.ADMIN)
                .orElseThrow(() -> new SecurityException("Invalid admin credentials or role"));

        return buildResponse(admin, jwtService.generateToken(admin));
    }

    private AuthTokenResponse buildResponse(User user, String token) {
        return AuthTokenResponse.builder()
                .token(token)
                .userId(user.getUserId().toString())
                .fullName(user.getFullName())
                .phoneNumber(user.getPhoneNumber())
                .email(user.getEmail())
                .role(user.getRole())
                .build();
    }
}
