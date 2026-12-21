/**
 * This Source Code Form is subject to the terms of the Mozilla Public License,
 * v. 2.0. If a copy of the MPL was not distributed with this file, You can
 * obtain one at http://mozilla.org/MPL/2.0/. OpenMRS is also distributed under
 * the terms of the Healthcare Disclaimer located at http://openmrs.org/license.
 *
 * Copyright (C) OpenMRS Inc. OpenMRS is a registered trademark and the OpenMRS
 * graphic logo is a trademark of OpenMRS Inc.
 */
package org.openmrs.aop;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.aopalliance.intercept.MethodInterceptor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.openmrs.api.VisitService;
import org.openmrs.api.context.Context;
import org.openmrs.test.jupiter.BaseContextSensitiveTest;
import org.springframework.aop.Advisor;
import org.springframework.aop.support.DefaultPointcutAdvisor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;

/**
 * Checks that advice can be added to a service and removed from it, whether the service is looked
 * up with {@link Context} or injected.
 */
public class ModuleAdviceRegistrationTest extends BaseContextSensitiveTest {
	
	@Autowired
	@Qualifier("visitService")
	private VisitService injectedVisitService;
	
	private int adviceCalls;
	
	private final MethodInterceptor advice = invocation -> {
		adviceCalls++;
		return invocation.proceed();
	};
	
	private final Advisor advisor = new DefaultPointcutAdvisor(advice);
	
	@AfterEach
	public void removeAddedAdvice() {
		Context.removeAdvice(VisitService.class, advice);
		Context.removeAdvisor(VisitService.class, advisor);
	}
	
	private int adviceCallsPerServiceCall(VisitService service) {
		adviceCalls = 0;
		service.getVisit(1);
		return adviceCalls;
	}
	
	@Test
	public void removeAdvice_shouldStopTheAdviceFromRunning() {
		Context.addAdvice(VisitService.class, advice);
		assertEquals(1, adviceCallsPerServiceCall(Context.getVisitService()));
		assertEquals(1, adviceCallsPerServiceCall(injectedVisitService));
		
		Context.removeAdvice(VisitService.class, advice);
		assertEquals(0, adviceCallsPerServiceCall(Context.getVisitService()));
		assertEquals(0, adviceCallsPerServiceCall(injectedVisitService));
	}
	
	@Test
	public void removeAdvisor_shouldStopTheAdvisorFromRunning() {
		Context.addAdvisor(VisitService.class, advisor);
		assertEquals(1, adviceCallsPerServiceCall(Context.getVisitService()));
		assertEquals(1, adviceCallsPerServiceCall(injectedVisitService));
		
		Context.removeAdvisor(VisitService.class, advisor);
		assertEquals(0, adviceCallsPerServiceCall(Context.getVisitService()));
		assertEquals(0, adviceCallsPerServiceCall(injectedVisitService));
	}
	
	@Test
	public void addAdvice_shouldNotAddTheSameAdviceTwice() {
		Context.addAdvice(VisitService.class, advice);
		Context.addAdvice(VisitService.class, advice);
		
		assertEquals(1, adviceCallsPerServiceCall(Context.getVisitService()));
	}
	
	@Test
	public void addAdvisor_shouldNotAddTheSameAdvisorTwice() {
		Context.addAdvisor(VisitService.class, advisor);
		Context.addAdvisor(VisitService.class, advisor);
		
		assertEquals(1, adviceCallsPerServiceCall(Context.getVisitService()));
	}
}
