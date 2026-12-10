package com.genbank.apnabank;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

@SpringBootTest(properties = "genbank.auto-open-browser=false")
@ActiveProfiles("test")
class GenBankApplicationTests {

	@Test
	void contextLoads() {
	}

}
