package com.genbank.apnabank;

import com.genbank.apnabank.config.BankConstants;
import com.genbank.apnabank.model.AccountStatus;
import com.genbank.apnabank.model.Transaction;
import com.genbank.apnabank.model.TransactionType;
import com.genbank.apnabank.model.User;
import com.genbank.apnabank.repository.AdminRepository;
import com.genbank.apnabank.repository.TransactionRepository;
import com.genbank.apnabank.repository.UserRepository;
import com.genbank.apnabank.service.BankingService;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpEntity;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestTemplate;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = "genbank.auto-open-browser=false")
@AutoConfigureMockMvc
@ActiveProfiles("test")
class BankControllerIntegrationTests {

    private static final String TEST_ADMIN_EMAIL = "admin@genbank.com";
    private static final String TEST_ADMIN_PASSWORD = "TestStrongAdmin@999";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private AdminRepository adminRepository;

    @Autowired
    private TransactionRepository transactionRepository;

    @Autowired
    private BankingService bankingService;

    @MockitoBean
    private RestTemplate restTemplate;

    @BeforeEach
    void cleanDatabase() {
        transactionRepository.deleteAll();
        userRepository.deleteAll();
    }

    private User registerViaMvc(String fullName, String email, String phone, String password) throws Exception {
        when(restTemplate.postForObject(endsWith("/verify"), any(HttpEntity.class), eq(Map.class)))
                .thenReturn(Map.of("status", "success"));

        mockMvc.perform(post("/signup")
                        .with(csrf())
                        .param("fullName", fullName)
                        .param("email", email)
                        .param("phone", phone)
                        .param("password", password)
                        .param("otp", "123456"))
                .andExpect(status().isOk())
                .andExpect(view().name("index"))
                .andExpect(model().attribute("activeTab", "user-login"));

        return userRepository.findByEmailIgnoreCase(email).orElseThrow();
    }

    @Test
    @DisplayName("GET / renders index with CSRF meta tags, security headers, and single provisioned admin")
    void homeSecurityHeadersAndSingleAdmin() throws Exception {
        mockMvc.perform(get("/"))
                .andExpect(status().isOk())
                .andExpect(view().name("index"))
                .andExpect(header().exists("Content-Security-Policy"))
                .andExpect(header().string("X-Frame-Options", "DENY"))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(content().string(Matchers.containsString("meta name=\"_csrf\"")));

        assertEquals(1, adminRepository.count());
        assertTrue(adminRepository.findByEmailIgnoreCase(TEST_ADMIN_EMAIL).isPresent());
    }

    @Test
    @DisplayName("POST /send-otp enforces CSRF, never leaks OTP in production mode, and handles errors safely")
    void sendOtpEndpoint_SecurityAndErrors() throws Exception {
        // 1. Missing CSRF token is blocked (403 Forbidden)
        mockMvc.perform(post("/send-otp").param("email", "alice@example.com"))
                .andExpect(status().isForbidden());

        // 2. Live email dispatched path never leaks OTP
        when(restTemplate.postForObject(endsWith("/generate"), any(HttpEntity.class), eq(Map.class)))
                .thenReturn(Map.of("otp", "654321", "email_sent", true, "message", "Dispatched"));

        mockMvc.perform(post("/send-otp").with(csrf()).param("email", "alice@example.com"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("success"))
                .andExpect(jsonPath("$.emailSent").value(true))
                .andExpect(jsonPath("$.otp").doesNotExist());

        // 3. Even if microservice returns email_sent=false with otp, demoMode=false hides otp
        when(restTemplate.postForObject(endsWith("/generate"), any(HttpEntity.class), eq(Map.class)))
                .thenReturn(Map.of("otp", "987654", "email_sent", false, "message", "Demo OTP"));

        mockMvc.perform(post("/send-otp").with(csrf()).param("email", "bob@example.com"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.otp").doesNotExist());

        // 4. Microservice offline returns 400 with generic message
        when(restTemplate.postForObject(endsWith("/generate"), any(HttpEntity.class), eq(Map.class)))
                .thenThrow(new RestClientException("secret-internal-host:8000 refused"));

        mockMvc.perform(post("/send-otp").with(csrf()).param("email", "charlie@example.com"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("error"))
                .andExpect(jsonPath("$.message").value(Matchers.not(Matchers.containsString("secret-internal-host"))));
    }

    @Test
    @DisplayName("POST /signup blocks Mass Assignment overwrite, weak passwords, missing CSRF, and invalid OTP")
    void signup_MassAssignmentAndValidationProtection() throws Exception {
        // 1. Missing CSRF blocked
        mockMvc.perform(post("/signup")
                        .param("fullName", "No Csrf")
                        .param("email", "nocsrf@example.com")
                        .param("phone", "9876543210")
                        .param("password", "StrongPass@123")
                        .param("otp", "123456"))
                .andExpect(status().isForbidden());

        // 2. Weak password (<8 chars) rejected server-side
        mockMvc.perform(post("/signup")
                        .with(csrf())
                        .param("fullName", "Weak Pass")
                        .param("email", "weak@example.com")
                        .param("phone", "9876543210")
                        .param("password", "12345")
                        .param("otp", "123456"))
                .andExpect(status().isOk())
                .andExpect(model().attribute("activeTab", "signup"))
                .andExpect(model().attributeExists("error"));
        assertTrue(userRepository.findByEmailIgnoreCase("weak@example.com").isEmpty());

        // 3. Register legitimate victim account
        User victim = registerViaMvc("Victim User", "victim@example.com", "9876543212", "VictimPass@123");
        Long victimId = victim.getId();

        // 4. Attempt Mass Assignment on /signup targeting victim's id, version, balance & status
        when(restTemplate.postForObject(endsWith("/verify"), any(HttpEntity.class), eq(Map.class)))
                .thenReturn(Map.of("status", "success"));
        mockMvc.perform(post("/signup")
                        .with(csrf())
                        .param("id", String.valueOf(victimId))
                        .param("version", String.valueOf(victim.getVersion()))
                        .param("balance", "999999.00")
                        .param("status", "FROZEN")
                        .param("fullName", "Attacker Name")
                        .param("email", "attacker@example.com")
                        .param("phone", "9876543219")
                        .param("password", "Attacker@123")
                        .param("otp", "123456"))
                .andExpect(status().isOk())
                .andExpect(model().attribute("activeTab", "user-login"));

        // Victim record MUST remain completely untouched!
        User reloadedVictim = userRepository.findById(victimId).orElseThrow();
        assertEquals("victim@example.com", reloadedVictim.getEmail());
        assertEquals("Victim User", reloadedVictim.getFullName());
        assertEquals(0, new BigDecimal("1000.00").compareTo(reloadedVictim.getBalance()));
        assertEquals(AccountStatus.ACTIVE, reloadedVictim.getStatus());

        // Attacker got a separate new row with server-assigned defaults
        User attacker = userRepository.findByEmailIgnoreCase("attacker@example.com").orElseThrow();
        assertNotEquals(victimId, attacker.getId());
        assertEquals(0, new BigDecimal("1000.00").compareTo(attacker.getBalance()));
        assertEquals(AccountStatus.ACTIVE, attacker.getStatus());
        assertEquals(BankConstants.BANK_IFSC, attacker.getIfscCode());
    }

    @Test
    @DisplayName("Role isolation, session fixation rotation, POST-only CSRF logout, and admin backdoor removal")
    void securityRoleIsolationSessionRotationAndLogout() throws Exception {
        // 1. Unauthenticated access redirects to /
        mockMvc.perform(get("/user/dashboard")).andExpect(status().is3xxRedirection()).andExpect(redirectedUrl("/"));
        mockMvc.perform(get("/admin/dashboard")).andExpect(status().is3xxRedirection()).andExpect(redirectedUrl("/"));

        User alice = registerViaMvc("Alice Patil", "alice@example.com", "9876543213", "Pass@1234");

        // 2. Session fixation check: session ID must rotate on login
        MockHttpSession preLoginSession = new MockHttpSession();
        String oldSessionId = preLoginSession.getId();

        MvcResult loginRes = mockMvc.perform(post("/user/login")
                        .session(preLoginSession)
                        .with(csrf())
                        .param("email", "alice@example.com")
                        .param("password", "Pass@1234"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/user/dashboard"))
                .andReturn();
        MockHttpSession userSession = (MockHttpSession) loginRes.getRequest().getSession(false);
        assertNotNull(userSession);
        assertNotEquals(oldSessionId, userSession.getId());

        // 3. Regular user cannot access admin dashboard or freeze endpoint
        mockMvc.perform(get("/admin/dashboard").session(userSession))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/"));

        mockMvc.perform(post("/admin/customer/freeze")
                        .with(csrf())
                        .session(userSession)
                        .param("userId", String.valueOf(alice.getId())))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/"));
        assertEquals(AccountStatus.ACTIVE, userRepository.findById(alice.getId()).orElseThrow().getStatus());

        // 4. GET /logout must NOT log the user out (POST + CSRF required)
        mockMvc.perform(get("/logout").session(userSession))
                .andExpect(status().isNotFound());
        mockMvc.perform(get("/user/dashboard").session(userSession))
                .andExpect(status().isOk());

        // 5. POST /logout without CSRF fails (403)
        mockMvc.perform(post("/logout").session(userSession))
                .andExpect(status().isForbidden());

        // 6. POST /logout with CSRF invalidates session cleanly
        mockMvc.perform(post("/logout").with(csrf()).session(userSession))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/?logout"));
        mockMvc.perform(get("/user/dashboard").session(userSession))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/"));

        // 7. Hardcoded backdoors and username-only admin login are rejected
        for (String badPass : List.of("Admin@123", "password123")) {
            mockMvc.perform(post("/admin/login")
                            .with(csrf())
                            .param("email", TEST_ADMIN_EMAIL)
                            .param("password", badPass))
                    .andExpect(status().isOk())
                    .andExpect(model().attribute("activeTab", "admin-login"))
                    .andExpect(model().attributeExists("error"));
        }
    }

    @Test
    @DisplayName("Brute-force protection locks login after repeated failed attempts")
    void loginBruteForceLockout() throws Exception {
        registerViaMvc("Lockout User", "lockout@example.com", "9876543217", "Correct@123");

        for (int i = 0; i < 5; i++) {
            mockMvc.perform(post("/user/login")
                            .with(csrf())
                            .with(req -> {
                                req.setRemoteAddr("198.51.100.42");
                                return req;
                            })
                            .param("email", "lockout@example.com")
                            .param("password", "WrongPassword"))
                    .andExpect(status().isOk())
                    .andExpect(model().attributeExists("error"));
        }

        // 6th attempt with the RIGHT password is still blocked during lockout window
        mockMvc.perform(post("/user/login")
                        .with(csrf())
                        .with(req -> {
                            req.setRemoteAddr("198.51.100.42");
                            return req;
                        })
                        .param("email", "lockout@example.com")
                        .param("password", "Correct@123"))
                .andExpect(status().isOk())
                .andExpect(model().attribute("error", Matchers.containsString("Too many failed login attempts")));
    }

    @Test
    @DisplayName("Full E2E: Signup -> Transfer -> Idempotency -> Admin Freeze/Unfreeze -> Search")
    void fullEndToEndBankingWorkflow() throws Exception {
        User sender = registerViaMvc("Sender One", "sender@example.com", "9876543214", "Sender@123");
        User receiver = registerViaMvc("Receiver Two", "receiver@example.com", "9876543215", "Receiver@123");

        MockHttpSession senderSession = (MockHttpSession) mockMvc.perform(post("/user/login")
                        .with(csrf())
                        .param("email", "sender@example.com")
                        .param("password", "Sender@123"))
                .andExpect(status().is3xxRedirection())
                .andReturn().getRequest().getSession(false);

        MvcResult dashRes = mockMvc.perform(get("/user/dashboard").session(senderSession))
                .andExpect(status().isOk())
                .andExpect(view().name("user_dashboard"))
                .andExpect(model().attributeExists("user", "transactions", "transferIdempotencyKey"))
                .andReturn();
        String idempotencyKey = (String) dashRes.getModelAndView().getModel().get("transferIdempotencyKey");

        // 1. Sub-paise fractional amount rejected
        mockMvc.perform(post("/user/transfer")
                        .with(csrf())
                        .session(senderSession)
                        .param("beneficiaryAccount", receiver.getAccountNumber())
                        .param("ifscCode", receiver.getIfscCode())
                        .param("amount", "10.005"))
                .andExpect(status().is3xxRedirection())
                .andExpect(flash().attributeExists("error"));

        // 2. Valid transfer succeeds with single-use idempotency key
        mockMvc.perform(post("/user/transfer")
                        .with(csrf())
                        .session(senderSession)
                        .param("idempotencyKey", idempotencyKey)
                        .param("beneficiaryAccount", receiver.getAccountNumber())
                        .param("ifscCode", receiver.getIfscCode())
                        .param("amount", "250.50"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/user/dashboard"))
                .andExpect(flash().attributeExists("message"));

        // 3. Replaying the same idempotency key is rejected
        mockMvc.perform(post("/user/transfer")
                        .with(csrf())
                        .session(senderSession)
                        .param("idempotencyKey", idempotencyKey)
                        .param("beneficiaryAccount", receiver.getAccountNumber())
                        .param("ifscCode", receiver.getIfscCode())
                        .param("amount", "250.50"))
                .andExpect(status().is3xxRedirection())
                .andExpect(flash().attribute("error", Matchers.containsString("Duplicate or expired")));

        assertEquals(0, new BigDecimal("749.50").compareTo(userRepository.findById(sender.getId()).orElseThrow().getBalance()));
        assertEquals(0, new BigDecimal("1250.50").compareTo(userRepository.findById(receiver.getId()).orElseThrow().getBalance()));

        // Verify HTML passbook does NOT leak password hash
        mockMvc.perform(get("/user/dashboard").session(senderSession))
                .andExpect(status().isOk())
                .andExpect(content().string(Matchers.containsString("749.50")))
                .andExpect(content().string(Matchers.not(Matchers.containsString("$2a$"))));

        // 4. Admin logs in via env-provisioned email & password, searches, freezes, unfreezes
        MockHttpSession adminSession = (MockHttpSession) mockMvc.perform(post("/admin/login")
                        .with(csrf())
                        .param("email", TEST_ADMIN_EMAIL)
                        .param("password", TEST_ADMIN_PASSWORD))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/admin/dashboard"))
                .andReturn().getRequest().getSession(false);

        mockMvc.perform(get("/admin/dashboard").session(adminSession).param("search", "Sender"))
                .andExpect(status().isOk())
                .andExpect(view().name("admin_dashboard"))
                .andExpect(model().attribute("customerCount", 2))
                .andExpect(content().string(Matchers.containsString("2,000.00")))
                .andExpect(content().string(Matchers.containsString(sender.getAccountNumber())));

        mockMvc.perform(post("/admin/customer/freeze")
                        .with(csrf())
                        .session(adminSession)
                        .param("userId", String.valueOf(sender.getId())))
                .andExpect(status().is3xxRedirection());

        // Frozen customer cannot transfer funds
        mockMvc.perform(post("/user/transfer")
                        .with(csrf())
                        .session(senderSession)
                        .param("beneficiaryAccount", receiver.getAccountNumber())
                        .param("ifscCode", receiver.getIfscCode())
                        .param("amount", "10.00"))
                .andExpect(status().is3xxRedirection())
                .andExpect(flash().attributeExists("error"));
        assertEquals(0, new BigDecimal("749.50").compareTo(userRepository.findById(sender.getId()).orElseThrow().getBalance()));

        // Admin unfreezes -> transfer works again
        mockMvc.perform(post("/admin/customer/unfreeze")
                        .with(csrf())
                        .session(adminSession)
                        .param("userId", String.valueOf(sender.getId())))
                .andExpect(status().is3xxRedirection());

        mockMvc.perform(post("/user/transfer")
                        .with(csrf())
                        .session(senderSession)
                        .param("beneficiaryAccount", receiver.getAccountNumber())
                        .param("ifscCode", receiver.getIfscCode())
                        .param("amount", "49.50"))
                .andExpect(status().is3xxRedirection())
                .andExpect(flash().attributeExists("message"));

        assertEquals(0, new BigDecimal("700.00").compareTo(userRepository.findById(sender.getId()).orElseThrow().getBalance()));
        assertEquals(0, new BigDecimal("1300.00").compareTo(userRepository.findById(receiver.getId()).orElseThrow().getBalance()));
    }

    @Test
    @DisplayName("CBS Admin Teller Credit Desk enforces ADMIN role, CSRF, and updates HTML passbook")
    void adminTellerCreditDesk_RoleCsrfAndLedger() throws Exception {
        User customer = registerViaMvc("Demo Customer", "demo.credit@example.com", "9876543216", "Pass@1234");
        MockHttpSession userSession = (MockHttpSession) mockMvc.perform(post("/user/login")
                        .with(csrf())
                        .param("email", "demo.credit@example.com")
                        .param("password", "Pass@1234"))
                .andExpect(status().is3xxRedirection())
                .andReturn().getRequest().getSession(false);

        // Regular customer cannot access admin teller credit endpoint
        mockMvc.perform(post("/admin/customer/credit")
                        .with(csrf())
                        .session(userSession)
                        .param("userId", String.valueOf(customer.getId()))
                        .param("amount", "500.00"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/"));

        // Admin login
        MockHttpSession adminSession = (MockHttpSession) mockMvc.perform(post("/admin/login")
                        .with(csrf())
                        .param("email", TEST_ADMIN_EMAIL)
                        .param("password", TEST_ADMIN_PASSWORD))
                .andExpect(status().is3xxRedirection())
                .andReturn().getRequest().getSession(false);

        // Missing CSRF is rejected with 403
        mockMvc.perform(post("/admin/customer/credit")
                        .session(adminSession)
                        .param("userId", String.valueOf(customer.getId()))
                        .param("amount", "500.00"))
                .andExpect(status().isForbidden());

        // Valid admin credit updates balance & records CSH ledger entry
        mockMvc.perform(post("/admin/customer/credit")
                        .with(csrf())
                        .session(adminSession)
                        .param("userId", String.valueOf(customer.getId()))
                        .param("amount", "500.00")
                        .param("narration", "Branch Demo Deposit"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/admin/dashboard"))
                .andExpect(flash().attributeExists("message"));

        assertEquals(0, new BigDecimal("1500.00").compareTo(userRepository.findById(customer.getId()).orElseThrow().getBalance()));

        mockMvc.perform(get("/user/dashboard").session(userSession))
                .andExpect(status().isOk())
                .andExpect(content().string(Matchers.containsString("1,500.00")))
                .andExpect(content().string(Matchers.containsString("Branch Demo Deposit")))
                .andExpect(content().string(Matchers.containsString("CSH")));
    }

    @Test
    @DisplayName("Concurrent transfers protect against double-spend and conserve total balance")
    void concurrentTransfers_NeverCauseOverdraftOrLostUpdate() throws Exception {
        User sender = registerViaMvc("Race Sender", "racesender@example.com", "9876543218", "Pass@1234");
        User receiver = registerViaMvc("Race Receiver", "racereceiver@example.com", "9876543219", "Pass@1234");

        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);

        java.util.concurrent.Callable<Boolean> attemptTransfer = () -> {
            ready.countDown();
            start.await();
            try {
                String res = bankingService.transferMoney(
                        sender.getId(),
                        receiver.getAccountNumber(),
                        receiver.getIfscCode(),
                        new BigDecimal("600.00"));
                return res.startsWith("SUCCESS");
            } catch (Exception optimisticLockOrRollback) {
                return false;
            }
        };

        Future<Boolean> f1 = pool.submit(attemptTransfer);
        Future<Boolean> f2 = pool.submit(attemptTransfer);
        ready.await();
        start.countDown();

        int successes = (f1.get() ? 1 : 0) + (f2.get() ? 1 : 0);
        pool.shutdown();

        User finalSender = userRepository.findById(sender.getId()).orElseThrow();
        User finalReceiver = userRepository.findById(receiver.getId()).orElseThrow();

        assertEquals(1, successes, "Exactly one ₹600 transfer should succeed; second must be rejected");
        assertEquals(0, new BigDecimal("400.00").compareTo(finalSender.getBalance()));
        assertEquals(0, new BigDecimal("1600.00").compareTo(finalReceiver.getBalance()));
        assertEquals(0, new BigDecimal("2000.00").compareTo(finalSender.getBalance().add(finalReceiver.getBalance())));
    }
}
