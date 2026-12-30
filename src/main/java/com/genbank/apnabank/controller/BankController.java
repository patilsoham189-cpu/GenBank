package com.genbank.apnabank.controller;

import com.genbank.apnabank.dto.AdminCreditRequest;
import com.genbank.apnabank.dto.SignupRequest;
import com.genbank.apnabank.dto.TransferRequest;
import com.genbank.apnabank.model.AccountStatus;
import com.genbank.apnabank.model.Admin;
import com.genbank.apnabank.model.Transaction;
import com.genbank.apnabank.model.User;
import com.genbank.apnabank.service.BankingService;
import com.genbank.apnabank.service.LoginAttemptService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import jakarta.validation.Valid;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.context.SecurityContextRepository;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.validation.BindingResult;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

import java.util.*;

@Controller
public class BankController {

    private static final Logger log = LoggerFactory.getLogger(BankController.class);
    private static final String SESSION_USER_ID = "currentUserId";
    private static final String SESSION_ADMIN_USER = "adminUser";
    private static final String SESSION_IDEMPOTENCY_TOKEN = "transferIdempotencyToken";

    private final BankingService bankingService;
    private final LoginAttemptService loginAttemptService;
    private final SecurityContextRepository securityContextRepository;

    public BankController(BankingService bankingService,
                          LoginAttemptService loginAttemptService,
                          SecurityContextRepository securityContextRepository) {
        this.bankingService = bankingService;
        this.loginAttemptService = loginAttemptService;
        this.securityContextRepository = securityContextRepository;
    }

    private void establishSecuritySession(HttpServletRequest request,
                                          HttpServletResponse response,
                                          String principalEmail,
                                          String role) {
        // Rotate session ID to prevent session fixation attacks
        HttpSession existing = request.getSession(true);
        request.changeSessionId();
        existing.removeAttribute(SESSION_USER_ID);
        existing.removeAttribute(SESSION_ADMIN_USER);

        UsernamePasswordAuthenticationToken auth = new UsernamePasswordAuthenticationToken(
                principalEmail,
                null,
                List.of(new SimpleGrantedAuthority("ROLE_" + role))
        );
        SecurityContext context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(auth);
        SecurityContextHolder.setContext(context);
        securityContextRepository.saveContext(context, request, response);
    }

    private String resolveClientIp(HttpServletRequest request) {
        String forwarded = request.getHeader("X-Forwarded-For");
        if (forwarded != null && !forwarded.isBlank()) {
            return forwarded.split(",")[0].trim();
        }
        return request.getRemoteAddr();
    }

    @GetMapping("/")
    public String showIndexPage() {
        return "index";
    }

    /**
     * CSRF-protected, IP-rate-limited AJAX endpoint to dispatch OTP.
     */
    @PostMapping("/send-otp")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> handleOtpRequest(@RequestParam String email,
                                                                HttpServletRequest httpRequest) {
        Map<String, Object> response = new HashMap<>();
        String clientIp = resolveClientIp(httpRequest);
        if (!loginAttemptService.allowOtpRequestForIp(clientIp)) {
            response.put("status", "error");
            response.put("message", "Too many verification requests from your network. Please wait and try again.");
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS).body(response);
        }
        try {
            Map<String, Object> otpResult = bankingService.sendOtpDetailed(email);
            boolean emailSent = Boolean.TRUE.equals(otpResult.get("emailSent"));
            boolean demoMode = Boolean.TRUE.equals(otpResult.get("demoMode"));
            response.put("status", "success");
            response.put("emailSent", emailSent);
            response.put("message", otpResult.get("message"));
            // Only return OTP when explicit DEMO_MODE=true is enabled and live email is off
            if (demoMode && otpResult.get("otp") != null) {
                response.put("otp", otpResult.get("otp"));
            }
            return ResponseEntity.ok(response);
        } catch (IllegalArgumentException | IllegalStateException e) {
            response.put("status", "error");
            response.put("message", e.getMessage());
            return ResponseEntity.badRequest().body(response);
        } catch (Exception e) {
            log.error("Unexpected error in /send-otp", e);
            response.put("status", "error");
            response.put("message", "Unable to dispatch verification code at this time.");
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(response);
        }
    }

    /**
     * Handles customer registration via dedicated SignupRequest DTO (prevents Mass Assignment).
     */
    @PostMapping("/signup")
    public String registerCustomer(@ModelAttribute @Valid SignupRequest signupRequest,
                                   BindingResult bindingResult,
                                   Model model) {
        if (bindingResult.hasErrors()) {
            String firstError = bindingResult.getFieldErrors().isEmpty()
                    ? "Please correct the form errors and try again."
                    : bindingResult.getFieldErrors().get(0).getDefaultMessage();
            model.addAttribute("error", firstError);
            model.addAttribute("activeTab", "signup");
            return "index";
        }
        boolean isOtpValid = bankingService.verifyOtp(signupRequest.getEmail(), signupRequest.getOtp());
        if (!isOtpValid) {
            model.addAttribute("error", "Invalid or Expired OTP! Registration Failed.");
            model.addAttribute("activeTab", "signup");
            return "index";
        }
        try {
            User registered = bankingService.registerCustomer(signupRequest);
            model.addAttribute("message", "Account Created Successfully! Account No: " + registered.getAccountNumber());
            model.addAttribute("activeTab", "user-login");
            return "index";
        } catch (IllegalArgumentException e) {
            model.addAttribute("error", e.getMessage());
            model.addAttribute("activeTab", "signup");
            return "index";
        }
    }

    @PostMapping("/user/login")
    public String userLogin(@RequestParam String email,
                            @RequestParam String password,
                            HttpServletRequest request,
                            HttpServletResponse response,
                            Model model) {
        String attemptKey = "user:" + resolveClientIp(request) + ":" + email.trim().toLowerCase(Locale.ROOT);
        if (loginAttemptService.isLoginBlocked(attemptKey)) {
            model.addAttribute("error", "Too many failed login attempts. Please wait 15 minutes and try again.");
            model.addAttribute("activeTab", "user-login");
            return "index";
        }

        Optional<User> userOpt = bankingService.loginUser(email, password);
        if (userOpt.isPresent()) {
            loginAttemptService.recordLoginSuccess(attemptKey);
            User user = userOpt.get();
            establishSecuritySession(request, response, user.getEmail(), "USER");
            request.getSession(false).setAttribute(SESSION_USER_ID, user.getId());
            return "redirect:/user/dashboard";
        }

        loginAttemptService.recordLoginFailure(attemptKey);
        log.warn("Failed user login attempt from IP {}", resolveClientIp(request));
        model.addAttribute("error", "Invalid User Credentials.");
        model.addAttribute("activeTab", "user-login");
        return "index";
    }

    @PostMapping("/admin/login")
    public String adminLogin(@RequestParam String email,
                             @RequestParam String password,
                             HttpServletRequest request,
                             HttpServletResponse response,
                             Model model) {
        String attemptKey = "admin:" + resolveClientIp(request) + ":" + email.trim().toLowerCase(Locale.ROOT);
        if (loginAttemptService.isLoginBlocked(attemptKey)) {
            model.addAttribute("error", "Too many failed login attempts. Please wait 15 minutes and try again.");
            model.addAttribute("activeTab", "admin-login");
            return "index";
        }

        Optional<Admin> adminOpt = bankingService.loginAdmin(email, password);
        if (adminOpt.isPresent()) {
            loginAttemptService.recordLoginSuccess(attemptKey);
            Admin admin = adminOpt.get();
            // Do not store password hash inside session
            Admin safeAdmin = new Admin();
            safeAdmin.setId(admin.getId());
            safeAdmin.setUsername(admin.getUsername());
            safeAdmin.setEmail(admin.getEmail());

            establishSecuritySession(request, response, admin.getEmail(), "ADMIN");
            request.getSession(false).setAttribute(SESSION_ADMIN_USER, safeAdmin);
            return "redirect:/admin/dashboard";
        }

        loginAttemptService.recordLoginFailure(attemptKey);
        log.warn("Failed admin login attempt from IP {}", resolveClientIp(request));
        model.addAttribute("error", "Invalid Admin Credentials.");
        model.addAttribute("activeTab", "admin-login");
        return "index";
    }

    /**
     * Retail customer dashboard — loads fresh account profile, passbook, and transfer idempotency key.
     */
    @GetMapping("/user/dashboard")
    public String showUserDashboard(HttpSession session, Model model) {
        Long userId = (Long) session.getAttribute(SESSION_USER_ID);
        if (userId == null) return "redirect:/";

        Optional<User> freshUser = bankingService.getUserById(userId);
        if (freshUser.isEmpty()) {
            session.invalidate();
            return "redirect:/";
        }

        User user = freshUser.get();
        // Scrub hash before exposing object to template model
        model.addAttribute("user", toSafeViewUser(user));

        List<Transaction> transactions = bankingService.getTransactionsForAccount(user.getAccountNumber());
        model.addAttribute("transactions", transactions);

        String idempotencyToken = UUID.randomUUID().toString();
        session.setAttribute(SESSION_IDEMPOTENCY_TOKEN, idempotencyToken);
        model.addAttribute("transferIdempotencyKey", idempotencyToken);

        return "user_dashboard";
    }

    /**
     * CBS Admin terminal — live metrics, customer search filter, and recent 50 clearing entries.
     */
    @GetMapping("/admin/dashboard")
    public String showAdminDashboard(@RequestParam(required = false) String search,
                                     HttpSession session, Model model) {
        Admin admin = (Admin) session.getAttribute(SESSION_ADMIN_USER);
        if (admin == null) return "redirect:/";
        model.addAttribute("admin", admin);

        List<User> customers = bankingService.searchUsers(search).stream()
                .map(this::toSafeViewUser)
                .toList();
        model.addAttribute("customers", customers);
        model.addAttribute("customerCount", bankingService.getAllUsers().size());
        model.addAttribute("totalDeposits", bankingService.getTotalDeposits());
        model.addAttribute("transactions", bankingService.getRecentBankTransactions());
        model.addAttribute("searchQuery", search != null ? search : "");
        return "admin_dashboard";
    }

    /**
     * Handles fund transfer with idempotency protection and graceful concurrency error handling.
     */
    @PostMapping("/user/transfer")
    public String transferMoney(@Valid @ModelAttribute TransferRequest transferRequest,
                                BindingResult bindingResult,
                                HttpSession session,
                                RedirectAttributes redirectAttributes) {
        Long userId = (Long) session.getAttribute(SESSION_USER_ID);
        if (userId == null) return "redirect:/";

        if (bindingResult.hasErrors()) {
            redirectAttributes.addFlashAttribute("error",
                    bindingResult.getFieldErrors().get(0).getDefaultMessage());
            return "redirect:/user/dashboard";
        }

        // Enforce single-use idempotency token when supplied by the browser form
        String expectedToken = (String) session.getAttribute(SESSION_IDEMPOTENCY_TOKEN);
        String submittedToken = transferRequest.getIdempotencyKey();
        if (submittedToken != null && !submittedToken.isBlank()) {
            if (expectedToken == null || !expectedToken.equals(submittedToken)) {
                redirectAttributes.addFlashAttribute("error", "Duplicate or expired transfer submission detected. Please try again.");
                return "redirect:/user/dashboard";
            }
            session.removeAttribute(SESSION_IDEMPOTENCY_TOKEN);
        }

        try {
            String result = bankingService.transferMoney(
                    userId,
                    transferRequest.getBeneficiaryAccount(),
                    transferRequest.getIfscCode(),
                    transferRequest.getAmount()
            );

            if (result.startsWith("SUCCESS")) {
                redirectAttributes.addFlashAttribute("message", result);
            } else {
                redirectAttributes.addFlashAttribute("error", result);
            }
        } catch (ObjectOptimisticLockingFailureException | CannotAcquireLockException e) {
            redirectAttributes.addFlashAttribute("error", "Transfer could not be completed due to a concurrent update. Please refresh and try again.");
        }
        return "redirect:/user/dashboard";
    }

    /**
     * Admin CBS action: teller cash credit into an active customer account.
     */
    @PostMapping("/admin/customer/credit")
    public String creditCustomer(@Valid @ModelAttribute AdminCreditRequest creditRequest,
                                 BindingResult bindingResult,
                                 HttpSession session,
                                 RedirectAttributes redirectAttributes) {
        Admin admin = (Admin) session.getAttribute(SESSION_ADMIN_USER);
        if (admin == null) return "redirect:/";

        if (bindingResult.hasErrors()) {
            redirectAttributes.addFlashAttribute("error",
                    bindingResult.getFieldErrors().get(0).getDefaultMessage());
            return "redirect:/admin/dashboard";
        }

        try {
            String result = bankingService.adminCreditAccount(
                    creditRequest.getUserId(),
                    creditRequest.getAmount(),
                    creditRequest.getNarration()
            );
            redirectAttributes.addFlashAttribute("message", result);
        } catch (IllegalArgumentException e) {
            redirectAttributes.addFlashAttribute("error", e.getMessage());
        } catch (ObjectOptimisticLockingFailureException | CannotAcquireLockException e) {
            redirectAttributes.addFlashAttribute("error", "Credit could not be completed due to a concurrent update. Please try again.");
        }
        return "redirect:/admin/dashboard";
    }

    /**
     * Admin CBS action: freeze a customer account.
     */
    @PostMapping("/admin/customer/freeze")
    public String freezeCustomer(@RequestParam Long userId, HttpSession session, RedirectAttributes redirectAttributes) {
        Admin admin = (Admin) session.getAttribute(SESSION_ADMIN_USER);
        if (admin == null) return "redirect:/";

        try {
            bankingService.updateAccountStatus(userId, AccountStatus.FROZEN);
            redirectAttributes.addFlashAttribute("message", "Customer account (ID: " + userId + ") is now FROZEN.");
        } catch (IllegalArgumentException e) {
            redirectAttributes.addFlashAttribute("error", e.getMessage());
        }
        return "redirect:/admin/dashboard";
    }

    /**
     * Admin CBS action: unfreeze / restore a customer account to ACTIVE.
     */
    @PostMapping("/admin/customer/unfreeze")
    public String unfreezeCustomer(@RequestParam Long userId, HttpSession session, RedirectAttributes redirectAttributes) {
        Admin admin = (Admin) session.getAttribute(SESSION_ADMIN_USER);
        if (admin == null) return "redirect:/";

        try {
            bankingService.updateAccountStatus(userId, AccountStatus.ACTIVE);
            redirectAttributes.addFlashAttribute("message", "Customer account (ID: " + userId + ") has been restored to ACTIVE.");
        } catch (IllegalArgumentException e) {
            redirectAttributes.addFlashAttribute("error", e.getMessage());
        }
        return "redirect:/admin/dashboard";
    }

    private User toSafeViewUser(User src) {
        User view = new User();
        view.setId(src.getId());
        view.setAccountNumber(src.getAccountNumber());
        view.setIfscCode(src.getIfscCode());
        view.setFullName(src.getFullName());
        view.setEmail(src.getEmail());
        view.setPhone(src.getPhone());
        view.setBalance(src.getBalance());
        view.setStatus(src.getStatus());
        view.setPassword(""); // Never expose password hash to templates
        return view;
    }
}
