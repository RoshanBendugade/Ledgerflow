package com.roshan.LedgerFlow;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableAsync;

@EnableAsync
@SpringBootApplication
public class LedgerFlowApplication {

	public static void main(String[] args) {
		SpringApplication.run(LedgerFlowApplication.class, args);
	}
}
