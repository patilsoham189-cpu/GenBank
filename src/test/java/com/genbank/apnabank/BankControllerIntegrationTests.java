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
        when(restTemplate.postForObject(endsWith("/verify"), any(), eq(Map.class)))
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

        return userRepository.findByEmail(email).orElseThrow();
    }

    // ---- Landing & DataInitializer Tests ----

    @Test
    @DisplayName("GET / should render index and DataInitializer should enforce single master admin")
    void homeAndSingleAdminCheck() throws Exception {
        mockMvc.perform(get("/"))
                .andExpect(status().isOk())
                .andExpect(view().name("index"));

        assertEquals(1, adminRepository.count());
        assertTrue(adminRepository.findByEmailIgnoreCase("admin@genbank.com").isPresent());
    }

    // ---- OTP Endpoint & CSRF Exemption Tests ----

    @Test
    @DisplayName("POST /send-otp works without CSRF token, detects duplicates, and handles offline microservice")
    void sendOtpEndpoint_AllCases() throws Exception {
        // 1. Live email dispatched path
        when(restTemplate.postForObject(endsWith("/generate"), any(), eq(Map.class)))
                .thenReturn(Map.of("otp", "654321", "email_sent", true, "message", "Dispatched"));

        mockMvc.perform(post("/send-otp").param("email", "alice@example.com"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("success"))
                .andExpect(jsonPath("$.emailSent").value(true))
                .andExpect(jsonPath("$.otp").doesNotExist());

        // 2. Demo fallback path (emailSent=false exposes demo OTP)
        when(restTemplate.postForObject(endsWith("/generate"), any(), eq(Map.class)))
                .thenReturn(Map.of("otp", "987654", "email_sent", false, "message", "Demo OTP"));

        mockMvc.perform(post("/send-otp").param("email", "bob@example.com"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("success"))
                .andExpect(jsonPath("$.emailSent").value(false))
                .andExpect(jsonPath("$.otp").value("987654"));

        // 3. Microservice offline returns 400 with clear message
        when(restTemplate.postForObject(endsWith("/generate"), any(), eq(Map.class)))
                .thenThrow(new RestClientException("Connection refused"));

        mockMvc.perform(post("/send-otp").param("email", "charlie@example.com"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("error"));

        // 4. Duplicate registered email returns 400
        registerViaMvc("Alice", "alice@example.com", "9876543210", "Pass@123");
        mockMvc.perform(post("/send-otp").param("email", "alice@example.com"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("error"));
    }

    // ---- Signup Validation & CSRF Enforcement ----

    @Test
    @DisplayName("POST /signup enforces CSRF, bean validation, OTP verification, and duplicate checks")
    void signup_ValidationAndSecurityCases() throws Exception {
        // 1. Missing CSRF token is blocked (403 Forbidden)
        mockMvc.perform(post("/signup")
                        .param("fullName", "No Csrf")
                        .param("email", "nocsrf@example.com")
                        .param("phone", "9876543210")
                        .param("password", "Pass@123")
                        .param("otp", "123456"))
                .andExpect(status().isForbidden());

        // 2. Invalid Indian phone number fails @Pattern validation
        mockMvc.perform(post("/signup")
                        .with(csrf())
                        .param("fullName", "Bad Phone")
                        .param("email", "badphone@example.com")
                        .param("phone", "12345")
                        .param("password", "Pass@123")
                        .param("otp", "123456"))
                .andExpect(status().isOk())
                .andExpect(view().name("index"))
                .andExpect(model().attribute("activeTab", "signup"))
                .andExpect(model().attributeExists("error"));
        assertTrue(userRepository.findByEmail("badphone@example.com").isEmpty());

        // 3. Invalid OTP is rejected
        when(restTemplate.postForObject(endsWith("/verify"), any(), eq(Map.class)))
                .thenThrow(new RestClientException("400 Bad Request"));

        mockMvc.perform(post("/signup")
                        .with(csrf())
                        .param("fullName", "Wrong Otp")
                        .param("email", "wrongotp@example.com")
                        .param("phone", "9876543211")
                        .param("password", "Pass@123")
                        .param("otp", "000000"))
                .andExpect(status().isOk())
                .andExpect(model().attribute("activeTab", "signup"))
                .andExpect(model().attributeExists("error"));
        assertTrue(userRepository.findByEmail("wrongotp@example.com").isEmpty());

        // 4. Valid registration creates account + ₹1000 reward + welcome ledger entry
        User alice = registerViaMvc("Alice Patil", "alice@example.com", "9876543212", "Pass@123");
        assertEquals(BankConstants.BANK_IFSC, alice.getIfscCode());
        assertEquals(0, new BigDecimal("1000.00").compareTo(alice.getBalance()));
        assertEquals(AccountStatus.ACTIVE, alice.getStatus());
        assertEquals(1, transactionRepository.findByAccountNumberOrderByCreatedAtDesc(alice.getAccountNumber()).size());

        // 5. Duplicate phone registration fails gracefully
        when(restTemplate.postForObject(endsWith("/verify"), any(), eq(Map.class)))
                .thenReturn(Map.of("status", "success"));
        mockMvc.perform(post("/signup")
                        .with(csrf())
                        .param("fullName", "Dup Phone")
                        .param("email", "other@example.com")
                        .param("phone", "9876543212")
                        .param("password", "Pass@123")
                        .param("otp", "123456"))
                .andExpect(status().isOk())
                .andExpect(model().attribute("activeTab", "signup"))
                .andExpect(model().attributeExists("error"));
    }

    // ---- Role Isolation, Session Security & Logout ----

    @Test
    @DisplayName("Dashboards and admin actions enforce authentication, role isolation, and logout invalidation")
    void securityRoleIsolationAndLogout() throws Exception {
        // 1. Unauthenticated access redirects to /
        mockMvc.perform(get("/user/dashboard")).andExpect(status().is3xxRedirection()).andExpect(redirectedUrl("/"));
        mockMvc.perform(get("/admin/dashboard")).andExpect(status().is3xxRedirection()).andExpect(redirectedUrl("/"));

        User alice = registerViaMvc("Alice Patil", "alice@example.com", "9876543213", "Pass@123");

        // 2. Customer logs in successfully
        MvcResult loginRes = mockMvc.perform(post("/user/login")
                        .with(csrf())
                        .param("email", "alice@example.com")
                        .param("password", "Pass@123"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/user/dashboard"))
                .andReturn();
        MockHttpSession userSession = (MockHttpSession) loginRes.getRequest().getSession(false);
        assertNotNull(userSession);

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

        // 4. Logout clears session
        mockMvc.perform(get("/logout").session(userSession))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/?logout"));

        mockMvc.perform(get("/user/dashboard").session(userSession))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/"));

        // 5. Admin login rejects username ("admin"), accepts only email ("admin@genbank.com")
        mockMvc.perform(post("/admin/login")
                        .with(csrf())
                        .param("email", "admin")
                        .param("password", "Admin@123"))
                .andExpect(status().isOk())
                .andExpect(model().attribute("activeTab", "admin-login"))
                .andExpect(model().attributeExists("error"));
    }

    // ---- End-to-End Transfer, Validation, Freeze/Unfreeze & Search Flow ----

    @Test
    @DisplayName("Full E2E: Signup -> Transfer -> Validation Failures -> Admin Freeze/Unfreeze -> Search")
    void fullEndToEndBankingWorkflow() throws Exception {
        User sender = registerViaMvc("Sender One", "sender@example.com", "9876543214", "Sender@123");
        User receiver = registerViaMvc("Receiver Two", "receiver@example.com", "9876543215", "Receiver@123");

        // Customer login
        MockHttpSession senderSession = (MockHttpSession) mockMvc.perform(post("/user/login")
                        .with(csrf())
                        .param("email", "sender@example.com")
                        .param("password", "Sender@123"))
                .andExpect(status().is3xxRedirection())
                .andReturn().getRequest().getSession(false);

        mockMvc.perform(get("/user/dashboard").session(senderSession))
                .andExpect(status().isOk())
                .andExpect(view().name("user_dashboard"))
                .andExpect(model().attributeExists("user", "transactions"));

        // 1. Transfer validation checks: below ₹1.00 rejected
        mockMvc.perform(post("/user/transfer")
                        .with(csrf())
                        .session(senderSession)
                        .param("beneficiaryAccount", receiver.getAccountNumber())
                        .param("ifscCode", receiver.getIfscCode())
                        .param("amount", "0.50"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/user/dashboard"))
                .andExpect(flash().attributeExists("error"));

        // 2. Overdraft rejected
        mockMvc.perform(post("/user/transfer")
                        .with(csrf())
                        .session(senderSession)
                        .param("beneficiaryAccount", receiver.getAccountNumber())
                        .param("ifscCode", receiver.getIfscCode())
                        .param("amount", "9999.00"))
                .andExpect(status().is3xxRedirection())
                .andExpect(flash().attributeExists("error"));

        // 3. Valid transfer of ₹250.50 updates both balances & passbooks
        mockMvc.perform(post("/user/transfer")
                        .with(csrf())
                        .session(senderSession)
                        .param("beneficiaryAccount", receiver.getAccountNumber())
                        .param("ifscCode", receiver.getIfscCode())
                        .param("amount", "250.50"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/user/dashboard"))
                .andExpect(flash().attributeExists("message"));

        User updatedSender = userRepository.findById(sender.getId()).orElseThrow();
        User updatedReceiver = userRepository.findById(receiver.getId()).orElseThrow();
        assertEquals(0, new BigDecimal("749.50").compareTo(updatedSender.getBalance()));
        assertEquals(0, new BigDecimal("1250.50").compareTo(updatedReceiver.getBalance()));

        List<Transaction> senderTxs = transactionRepository.findByAccountNumberOrderByCreatedAtDesc(sender.getAccountNumber());
        assertEquals(2, senderTxs.size());
        assertEquals(TransactionType.DEBIT, senderTxs.get(0).getType());

        // Verify updated balance and debit passbook entry literally render in sender's HTML dashboard
        mockMvc.perform(get("/user/dashboard").session(senderSession))
                .andExpect(status().isOk())
                .andExpect(content().string(Matchers.containsString("749.50")))
                .andExpect(content().string(Matchers.containsString("Fund Transfer to Receiver Two")))
                .andExpect(content().string(Matchers.containsString(senderTxs.get(0).getReferenceId())));

        // Verify credited balance and credit passbook entry literally render in receiver's HTML dashboard
        MockHttpSession receiverSession = (MockHttpSession) mockMvc.perform(post("/user/login")
                        .with(csrf())
                        .param("email", "receiver@example.com")
                        .param("password", "Receiver@123"))
                .andExpect(status().is3xxRedirection())
                .andReturn().getRequest().getSession(false);

        mockMvc.perform(get("/user/dashboard").session(receiverSession))
                .andExpect(status().isOk())
                .andExpect(content().string(Matchers.containsString("1,250.50")))
                .andExpect(content().string(Matchers.containsString("Fund Transfer from Sender One")))
                .andExpect(content().string(Matchers.containsString(senderTxs.get(0).getReferenceId())));

        // 4. Admin logs in via email, searches customers, and freezes sender
        MockHttpSession adminSession = (MockHttpSession) mockMvc.perform(post("/admin/login")
                        .with(csrf())
                        .param("email", "admin@genbank.com")
                        .param("password", "Admin@123"))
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
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/admin/dashboard"));

        // 5. Frozen customer cannot transfer funds
        mockMvc.perform(post("/user/transfer")
                        .with(csrf())
                        .session(senderSession)
                        .param("beneficiaryAccount", receiver.getAccountNumber())
                        .param("ifscCode", receiver.getIfscCode())
                        .param("amount", "10.00"))
                .andExpect(status().is3xxRedirection())
                .andExpect(flash().attributeExists("error"));
        assertEquals(0, new BigDecimal("749.50").compareTo(userRepository.findById(sender.getId()).orElseThrow().getBalance()));

        // 6. Admin unfreezes customer -> transfer succeeds again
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
    @DisplayName("Concurrent transfers protect against double-spend and conserve total balance")
    void concurrentTransfers_NeverCauseOverdraftOrLostUpdate() throws Exception {
        User sender = registerViaMvc("Race Sender", "racesender@example.com", "9876543218", "Pass@123");
        User receiver = registerViaMvc("Race Receiver", "racereceiver@example.com", "9876543219", "Pass@123");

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

        // At most ONE ₹600 transfer may succeed out of a ₹1,000 balance
        assertEquals(1, successes, "Exactly one ₹600 transfer should succeed; second must be rejected");
        assertEquals(0, new BigDecimal("400.00").compareTo(finalSender.getBalance()));
        assertEquals(0, new BigDecimal("1600.00").compareTo(finalReceiver.getBalance()));
        assertEquals(0, new BigDecimal("2000.00").compareTo(finalSender.getBalance().add(finalReceiver.getBalance())));
    }
}
