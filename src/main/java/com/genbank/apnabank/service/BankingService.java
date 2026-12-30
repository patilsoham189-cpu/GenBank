package com.genbank.apnabank.service;

import com.genbank.apnabank.config.BankConstants;
import com.genbank.apnabank.dto.SignupRequest;
import com.genbank.apnabank.model.AccountStatus;
import com.genbank.apnabank.model.Admin;
import com.genbank.apnabank.model.Transaction;
import com.genbank.apnabank.model.TransactionType;
import com.genbank.apnabank.model.User;
import com.genbank.apnabank.repository.AdminRepository;
import com.genbank.apnabank.repository.TransactionRepository;
import com.genbank.apnabank.repository.UserRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.client.RestTemplate;

import java.math.BigDecimal;
import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;

@Service
public class BankingService {

    private static final Logger log = LoggerFactory.getLogger(BankingService.class);
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();
    private static final BigDecimal MAX_SINGLE_TRANSFER = new BigDecimal("100000.00");

    private final UserRepository userRepository;
    private final AdminRepository adminRepository;
    private final TransactionRepository transactionRepository;
    private final PasswordEncoder passwordEncoder;
    private final RestTemplate restTemplate;

    @Value("${genbank.otp.service.url:}")
    private String otpServiceUrl;

    @Value("${genbank.otp.service.host:}")
    private String otpServiceHost;

    @Value("${genbank.otp.service.api-key:}")
    private String otpServiceApiKey;

    @Value("${genbank.otp.demo-mode:false}")
    private boolean otpDemoMode;

    @Value("${genbank.signup.welcome-bonus:1000.00}")
    private BigDecimal signupWelcomeBonus = new BigDecimal("1000.00");

    private String resolveOtpBaseUrl() {
        if (otpServiceUrl != null && !otpServiceUrl.isBlank()) {
            return otpServiceUrl.trim().replaceAll("/+$", "");
        }
        if (otpServiceHost != null && !otpServiceHost.isBlank()) {
            String host = otpServiceHost.trim();
            if (!host.startsWith("http://") && !host.startsWith("https://")) {
                host = "https://" + host;
            }
            return host.replaceAll("/+$", "") + "/api/otp";
        }
        return "http://127.0.0.1:8000/api/otp";
    }

    private HttpEntity<Map<String, String>> buildOtpRequestEntity(Map<String, String> body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (otpServiceApiKey != null && !otpServiceApiKey.isBlank()) {
            headers.set("X-Internal-API-Key", otpServiceApiKey.trim());
        }
        return new HttpEntity<>(body, headers);
    }

    private String normalizeEmail(String email) {
        return email == null ? "" : email.trim().toLowerCase(Locale.ROOT);
    }

    /**
     * Constructor injection for all dependencies.
     */
    public BankingService(UserRepository userRepository,
                          AdminRepository adminRepository,
                          TransactionRepository transactionRepository,
                          PasswordEncoder passwordEncoder,
                          RestTemplate restTemplate) {
        this.userRepository = userRepository;
        this.adminRepository = adminRepository;
        this.transactionRepository = transactionRepository;
        this.passwordEncoder = passwordEncoder;
        this.restTemplate = restTemplate;
    }

    /**
     * Registers a new customer from a validated SignupRequest DTO, preventing mass assignment.
     */
    @Transactional
    public User registerCustomer(SignupRequest signupRequest) {
        User newUser = new User();
        newUser.setFullName(signupRequest.getFullName().trim());
        newUser.setEmail(normalizeEmail(signupRequest.getEmail()));
        newUser.setPhone(signupRequest.getPhone().trim());
        newUser.setPassword(signupRequest.getPassword());
        return registerUser(newUser);
    }

    /**
     * Registers a new user with pre-flight duplicate checks, active status, BCrypt-hashed password,
     * CSPRNG account number, configurable welcome bonus, and opening ledger entry.
     * Explicitly clears id/version to guarantee INSERT semantics (never merge/overwrite).
     */
    @Transactional
    public User registerUser(User user) {
        String cleanEmail = normalizeEmail(user.getEmail());
        String cleanPhone = user.getPhone() == null ? "" : user.getPhone().trim();

        if (userRepository.existsByEmailIgnoreCase(cleanEmail) || userRepository.existsByPhone(cleanPhone)) {
            throw new IllegalArgumentException("Unable to complete registration. The provided email or phone number may already be in use.");
        }

        // Generate unique account number using CSPRNG
        String accNum;
        do {
            long digits = 1000000000L + (Math.abs(SECURE_RANDOM.nextLong()) % 900000000L);
            accNum = BankConstants.ACCOUNT_PREFIX + digits;
        } while (userRepository.existsByAccountNumber(accNum));

        // Force INSERT semantics & server-controlled fields (defense in depth against mass assignment)
        user.setId(null);
        user.setVersion(null);
        user.setEmail(cleanEmail);
        user.setPhone(cleanPhone);
        user.setAccountNumber(accNum);
        user.setIfscCode(BankConstants.BANK_IFSC);
        user.setStatus(AccountStatus.ACTIVE);

        BigDecimal openingBalance = (signupWelcomeBonus != null && signupWelcomeBonus.compareTo(BigDecimal.ZERO) > 0)
                ? signupWelcomeBonus.setScale(2, java.math.RoundingMode.HALF_UP)
                : BigDecimal.ZERO.setScale(2, java.math.RoundingMode.HALF_UP);
        user.setBalance(openingBalance);
        user.setPassword(passwordEncoder.encode(user.getPassword()));

        User savedUser = userRepository.save(user);

        if (openingBalance.compareTo(BigDecimal.ZERO) > 0) {
            String refId = generateReferenceId("REW");
            Transaction welcomeTx = new Transaction(
                    savedUser.getId(),
                    refId,
                    savedUser.getAccountNumber(),
                    "SYSTEM",
                    "GenBank Digital Onboarding",
                    TransactionType.CREDIT,
                    openingBalance,
                    openingBalance,
                    "Initial Digital Account Activation Reward"
            );
            transactionRepository.save(welcomeTx);
        }

        return savedUser;
    }

    /**
     * Authenticates a retail customer strictly via BCrypt hash verification.
     * Passwords are never trimmed; plaintext passwords are never accepted.
     */
    public Optional<User> loginUser(String email, String password) {
        if (email == null || password == null || password.isEmpty()) return Optional.empty();
        String cleanEmail = normalizeEmail(email);

        Optional<User> userOpt = userRepository.findByEmailIgnoreCase(cleanEmail);
        if (userOpt.isPresent()) {
            User user = userOpt.get();
            String storedHash = user.getPassword();
            if (storedHash != null && storedHash.startsWith("$2") && passwordEncoder.matches(password, storedHash)) {
                return Optional.of(user);
            }
        }
        return Optional.empty();
    }

    /**
     * Authenticates an admin strictly by official email and BCrypt password hash.
     * No hardcoded passwords or plaintext fallbacks are permitted.
     */
    public Optional<Admin> loginAdmin(String email, String password) {
        if (email == null || password == null || password.isEmpty()) return Optional.empty();
        String cleanEmail = normalizeEmail(email);

        Optional<Admin> adminOpt = adminRepository.findByEmailIgnoreCase(cleanEmail);
        if (adminOpt.isPresent()) {
            Admin admin = adminOpt.get();
            String storedHash = admin.getPassword();
            if (storedHash != null && storedHash.startsWith("$2") && passwordEncoder.matches(password, storedHash)) {
                return Optional.of(admin);
            }
        }
        return Optional.empty();
    }

    /**
     * Returns all retail customer accounts.
     */
    public List<User> getAllUsers() {
        return userRepository.findAll();
    }

    /**
     * Filters retail customers by search query (name, account number, or email).
     */
    public List<User> searchUsers(String query) {
        if (query == null || query.trim().isEmpty()) {
            return userRepository.findAll();
        }
        String cleanQuery = query.trim();
        return userRepository.findByFullNameContainingIgnoreCaseOrAccountNumberContainingIgnoreCaseOrEmailContainingIgnoreCase(
                cleanQuery, cleanQuery, cleanQuery);
    }

    /**
     * Calculates the total deposit balance across all customer accounts via SQL aggregate.
     */
    public BigDecimal getTotalDeposits() {
        BigDecimal total = userRepository.sumAllBalances();
        return total != null ? total : BigDecimal.ZERO;
    }

    /**
     * Dispatches an OTP via the authenticated FastAPI microservice.
     */
    public String sendOtp(String email) {
        Object otp = sendOtpDetailed(email).get("otp");
        return otp != null ? otp.toString() : "";
    }

    /**
     * Dispatches an OTP and returns delivery metadata.
     * Never exposes the OTP value or logs it in plaintext unless explicit demo mode is enabled.
     */
    public Map<String, Object> sendOtpDetailed(String email) {
        String cleanEmail = normalizeEmail(email);
        if (cleanEmail.isEmpty() || !cleanEmail.contains("@")) {
            throw new IllegalArgumentException("Please provide a valid email address for OTP verification.");
        }
        if (userRepository.existsByEmailIgnoreCase(cleanEmail)) {
            throw new IllegalArgumentException("If this email is eligible, a verification code has been dispatched.");
        }
        try {
            Map<String, String> payload = new HashMap<>();
            payload.put("email", cleanEmail);
            Map<?, ?> response = restTemplate.postForObject(
                    resolveOtpBaseUrl() + "/generate",
                    buildOtpRequestEntity(payload),
                    Map.class
            );

            Map<String, Object> result = new HashMap<>();
            boolean emailSent = (response != null && Boolean.TRUE.equals(response.get("email_sent")));
            String message = emailSent
                    ? "Verification code dispatched! Please check your email inbox."
                    : "Verification code dispatched! Check your configured delivery channel.";

            if (otpDemoMode && !emailSent && response != null && response.get("otp") != null) {
                result.put("otp", response.get("otp").toString());
            }

            result.put("emailSent", emailSent);
            result.put("demoMode", otpDemoMode && !emailSent);
            result.put("message", message);
            log.info("OTP request processed (emailSent={})", emailSent);
            return result;
        } catch (RestClientResponseException e) {
            if (e.getStatusCode().value() == 429) {
                throw new IllegalArgumentException("Too many OTP requests. Please wait a few minutes and try again.", e);
            }
            if (e.getStatusCode().value() == 422) {
                throw new IllegalArgumentException("Please provide a valid email address for OTP verification.", e);
            }
            log.warn("OTP microservice rejected request with HTTP {}", e.getStatusCode().value());
            throw new IllegalArgumentException("Unable to dispatch verification code at this time. Please try again later.", e);
        } catch (RestClientException e) {
            log.error("OTP microservice connectivity failure", e);
            throw new IllegalStateException("Verification service is temporarily unavailable. Please try again later.", e);
        } catch (Exception e) {
            log.error("Unexpected error during OTP dispatch", e);
            throw new IllegalStateException("Unable to dispatch verification code at this time. Please try again later.", e);
        }
    }

    /**
     * Verifies an OTP against the authenticated FastAPI microservice.
     */
    public boolean verifyOtp(String email, String otp) {
        if (email == null || otp == null || !otp.trim().matches("\\d{6}")) {
            return false;
        }
        try {
            Map<String, String> payload = new HashMap<>();
            payload.put("email", normalizeEmail(email));
            payload.put("otp", otp.trim());
            restTemplate.postForObject(
                    resolveOtpBaseUrl() + "/verify",
                    buildOtpRequestEntity(payload),
                    Map.class
            );
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Fetches the latest user data by ID from the database.
     */
    @Transactional(readOnly = true)
    public Optional<User> getUserById(Long id) {
        return userRepository.findById(id);
    }

    /**
     * Executes a funds transfer between accounts:
     * - Enforces min/max/2-decimal precision
     * - Enforces ACTIVE status on sender and beneficiary
     * - Prevents self-transfers and overdrafts
     * - Uses deterministic save order to reduce deadlock risk
     * - Records dual passbook ledger transactions (DEBIT & CREDIT)
     */
    @Transactional
    public String transferMoney(Long senderId, String targetAccount, String ifscCode, BigDecimal amount) {
        if (amount == null || amount.compareTo(BigDecimal.ONE) < 0) {
            return "Invalid transfer amount. Minimum transfer is ₹1.00.";
        }
        if (amount.scale() > 2) {
            return "Invalid transfer amount. Maximum 2 decimal places are allowed.";
        }
        if (amount.compareTo(MAX_SINGLE_TRANSFER) > 0) {
            return "Transfer rejected: Maximum single transfer amount is ₹1,00,000.00.";
        }

        BigDecimal normalizedAmount = amount.setScale(2, java.math.RoundingMode.UNNECESSARY);
        String cleanAccount = targetAccount == null ? "" : targetAccount.trim().toUpperCase(Locale.ROOT);
        String cleanIfsc = ifscCode == null ? "" : ifscCode.trim().toUpperCase(Locale.ROOT);

        User sender = userRepository.findById(senderId)
                .orElseThrow(() -> new RuntimeException("Sender account not found."));

        if (sender.getStatus() != AccountStatus.ACTIVE) {
            return "Transfer rejected: Your account is currently " + sender.getStatus() + ". Please contact branch support.";
        }

        if (sender.getBalance().compareTo(normalizedAmount) < 0) {
            return "Insufficient funds. Available balance: ₹" + sender.getBalance();
        }

        Optional<User> beneficiaryOpt = userRepository.findByAccountNumberAndIfscCode(cleanAccount, cleanIfsc);
        if (beneficiaryOpt.isEmpty()) {
            // Generic message to prevent account-number / IFSC enumeration
            return "Unable to verify beneficiary details. Please check the account number and IFSC code.";
        }

        User beneficiary = beneficiaryOpt.get();

        if (sender.getId().equals(beneficiary.getId())) {
            return "Cannot transfer funds to your own account.";
        }

        if (beneficiary.getStatus() != AccountStatus.ACTIVE) {
            return "Transfer rejected: Beneficiary account cannot receive funds at this time.";
        }

        // Apply ledger adjustments
        sender.setBalance(sender.getBalance().subtract(normalizedAmount));
        beneficiary.setBalance(beneficiary.getBalance().add(normalizedAmount));

        // Deterministic persistence order to minimize deadlocks during bidirectional transfers
        if (sender.getId() < beneficiary.getId()) {
            userRepository.save(sender);
            userRepository.save(beneficiary);
        } else {
            userRepository.save(beneficiary);
            userRepository.save(sender);
        }

        // Record persistent double-entry clearing transactions
        String refId = generateReferenceId("TXN");

        Transaction debitTx = new Transaction(
                sender.getId(),
                refId,
                sender.getAccountNumber(),
                beneficiary.getAccountNumber(),
                beneficiary.getFullName(),
                TransactionType.DEBIT,
                normalizedAmount,
                sender.getBalance(),
                "Fund Transfer to " + beneficiary.getFullName() + " (" + beneficiary.getAccountNumber() + ")"
        );
        transactionRepository.save(debitTx);

        Transaction creditTx = new Transaction(
                beneficiary.getId(),
                refId,
                beneficiary.getAccountNumber(),
                sender.getAccountNumber(),
                sender.getFullName(),
                TransactionType.CREDIT,
                normalizedAmount,
                beneficiary.getBalance(),
                "Fund Transfer from " + sender.getFullName() + " (" + sender.getAccountNumber() + ")"
        );
        transactionRepository.save(creditTx);

        return "SUCCESS: ₹" + normalizedAmount + " transferred to " + beneficiary.getFullName() + " (Ref: " + refId + ").";
    }

    /**
     * Admin CBS teller action: credits funds to an active customer account and records a CREDIT ledger entry.
     */
    @Transactional
    public String adminCreditAccount(Long userId, BigDecimal amount, String narration) {
        if (amount == null || amount.compareTo(BigDecimal.ONE) < 0) {
            throw new IllegalArgumentException("Invalid credit amount. Minimum credit is ₹1.00.");
        }
        if (amount.scale() > 2) {
            throw new IllegalArgumentException("Invalid credit amount. Maximum 2 decimal places are allowed.");
        }
        if (amount.compareTo(MAX_SINGLE_TRANSFER) > 0) {
            throw new IllegalArgumentException("Credit rejected: Maximum single teller credit is ₹1,00,000.00.");
        }

        User user = userRepository.findById(userId)
                .orElseThrow(() -> new IllegalArgumentException("Account not found."));

        if (user.getStatus() != AccountStatus.ACTIVE) {
            throw new IllegalArgumentException("Credit rejected: Account is currently " + user.getStatus() + ".");
        }

        BigDecimal normalizedAmount = amount.setScale(2, java.math.RoundingMode.UNNECESSARY);
        String cleanNarration = (narration == null || narration.trim().isEmpty())
                ? "CBS Branch Teller Cash Deposit"
                : narration.trim();
        if (cleanNarration.length() > 120) {
            cleanNarration = cleanNarration.substring(0, 120);
        }

        user.setBalance(user.getBalance().add(normalizedAmount));
        userRepository.save(user);

        String refId = generateReferenceId("CSH");
        Transaction creditTx = new Transaction(
                user.getId(),
                refId,
                user.getAccountNumber(),
                "CBS-TELLER",
                "GenBank Branch Teller",
                TransactionType.CREDIT,
                normalizedAmount,
                user.getBalance(),
                cleanNarration
        );
        transactionRepository.save(creditTx);

        log.info("CBS admin credited ₹{} to account ID {} (Ref: {})", normalizedAmount, userId, refId);
        return "SUCCESS: ₹" + normalizedAmount + " credited to " + user.getFullName() + " (Ref: " + refId + ").";
    }

    /**
     * Admin action: updates customer account status (e.g. ACTIVE, FROZEN, BLOCKED).
     */
    @Transactional
    public void updateAccountStatus(Long userId, AccountStatus status) {
        User user = userRepository.findById(userId)
                .orElseThrow(() -> new IllegalArgumentException("Account not found."));
        user.setStatus(status);
        userRepository.save(user);
        log.info("CBS admin updated account ID {} status to {}", userId, status);
    }

    /**
     * Retrieves chronological passbook transactions for a specific account.
     */
    @Transactional(readOnly = true)
    public List<Transaction> getTransactionsForAccount(String accountNumber) {
        return transactionRepository.findByAccountNumberOrderByCreatedAtDesc(accountNumber);
    }

    /**
     * Retrieves the 50 most recent bank-wide clearing transactions for the CBS terminal.
     */
    @Transactional(readOnly = true)
    public List<Transaction> getRecentBankTransactions() {
        return transactionRepository.findTop50ByOrderByCreatedAtDesc();
    }

    /**
     * Helper to create collision-resistant clearing reference IDs using CSPRNG.
     */
    private String generateReferenceId(String prefix) {
        String timestamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMddHHmmss"));
        String entropy = UUID.randomUUID().toString().replace("-", "").substring(0, 8).toUpperCase(Locale.ROOT);
        return prefix + timestamp + entropy;
    }
}
