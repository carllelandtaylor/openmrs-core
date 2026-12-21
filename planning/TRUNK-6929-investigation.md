# Implementation Plan: Run module advice after authorization and validation again on 2.9.x

**Status:** Fix A chosen and implemented on 2026-12-21. All checks in the Test Plan are done.
**Requirements and specs:** https://openmrs.atlassian.net/browse/TRUNK-6929
**Base branch:** `2.9.x`
**Created:** 2026-12-21

---

## Requirements Summary

- On 2.9.x, advice that modules add to core services with `Context.addAdvice` runs before authorization and validation, and outside the service's transaction.
- On 2.8.x it ran after both, inside the transaction. The fix must restore that.
- Service events, added in 2.9.0, must keep working exactly as intended (see "Behaviour to preserve").
- The change of order was not intended: https://github.com/openmrs/openmrs-core/pull/6084#issuecomment-7911100887
- It should be fixed before 2.9.0 is released: https://github.com/openmrs/openmrs-core/pull/6084#issuecomment-7873523063
- Rafal Korytkowski asked to review the fix.

## Background

### What the PR that caused this was for

https://github.com/openmrs/openmrs-core/pull/6084 (ticket: https://openmrs.atlassian.net/browse/TRUNK-6429) lets modules react to data changes without wrapping advice around core services. It added:

1. **Service events.** Core publishes `SaveServiceEvent`, `VoidServiceEvent`, `UnvoidServiceEvent`, `RetireServiceEvent`, `UnretireServiceEvent` or `PurgeServiceEvent` when a matching method is called on an `OpenmrsService` and its first argument is an `OpenmrsObject`. `create*` methods also publish `SaveServiceEvent`. **This is the part that caused the bug.**
2. **Database events.** A Hibernate interceptor publishes `SaveDbEvent` and `DeleteDbEvent`. It does not use the aspect.
3. **An outbox.** Events that have an `@OutboxEventListener` are saved to the `outbox_event` table in the same transaction as the change, and delivered later by a background task that retries failures.
4. **Supporting code.** An aggregator that combines one transaction's events, and more `SchedulerService` methods.

Usage is documented at https://openmrs.atlassian.net/wiki/spaces/docs/pages/1079803925/Application+Events

### Why it used an aspect

The events were first going to be published from `RequiredDataAdvice`. That runs before the transaction starts, and the events need to be inside it, so `OpenmrsServiceEventAdvice` was written as an `@Aspect` instead: https://github.com/openmrs/openmrs-core/pull/6084#discussion_r3280835653

Spring ignores `@Aspect` classes unless support is turned on, so the PR added this to `api/src/main/resources/applicationContext-service.xml`:

```xml
<aop:aspectj-autoproxy proxy-target-class="true" />
```

`OpenmrsServiceEventAdvice` is the only `@Aspect` class in core on 2.9.x.

### How that changed the order

Each core service is two Spring beans. For visits:

- `visitServiceTarget` is the implementation.
- `visitService` is a `TransactionProxyFactoryBean` proxy that adds authorization, required data and validation, logging and the transaction.

The aspect's pointcuts match both, so Spring also wraps the `visitService` proxy in another proxy. `ServiceContext.addAdvice` adds module advice to the outermost proxy, which is now that extra one.

Before (2.8.x):

```
Proxy 1: TransactionProxyFactoryBean
    authorization
    required data + validation
    logging
    start transaction
    MODULE ADVICE
  Proxy 2: Spring's automatic proxy
      join the transaction
    VisitServiceImpl.saveVisit
```

After (2.9.x):

```
Proxy 1: event aspect                  <- the extra proxy
    event aspect (does nothing here)
    MODULE ADVICE
  Proxy 2: TransactionProxyFactoryBean
      authorization
      required data + validation
      logging
      start transaction
    Proxy 3: Spring's automatic proxy
        join the transaction
        event aspect (publishes the event)
      VisitServiceImpl.saveVisit
```

The aspect already skips publishing when its target is a proxy (`AopUtils.isAopProxy`), so that events are not published twice. That avoids duplicates but leaves the extra proxy in place. For core services the extra proxy does nothing useful: the event is published from the inner one.

### Effects of the bug

- Module advice runs for calls the user is not authorized to make.
- It runs for objects that then fail validation.
- Work it does after `proceed()` does not commit or roll back with the save.
- If it wraps `proceed()` in a transaction, a rejected save makes the caller's commit fail with `UnexpectedRollbackException`, even if the caller catches the original exception. With no caller transaction, it clears the Hibernate session instead.

### Confirmed so far

- Five tests on `VisitService`, covering the effects above, all fail on `2.9.x` at 81e64b464.
- The same five tests were reported to pass on 2.9.x with the autoproxy line commented out. That is not a fix, because it stops service events.
- https://github.com/openmrs/openmrs-core/pull/6941 is not the cause: reverting its files was reported to change nothing.
- 2.7.0 was reported to run module advice outside the transaction too, so 2.8.x is the version to compare with.
- `master` turns on the same support with `@EnableAspectJAutoProxy` in `AOPConfig.java`. Whether it has this bug has not been tested.

## Behaviour to preserve

1. Each call publishes its event exactly once.
2. The event is published inside the service's transaction, before the implementation runs.
3. A synchronous listener that throws stops the call and rolls the transaction back. This is intentional and documented in `OpenmrsServiceEventAdvice`.
4. A synchronous listener can change the object before it is saved.
5. A call that rolls back leaves nothing in the outbox.
6. Unauthorized calls and calls that fail validation publish no service event.
7. Services defined by modules still publish events.

## Key Decisions

| Decision | Options Considered | Chosen | Rationale |
|----------|-------------------|--------|-----------|
| How to restore the order | A, B, C, D, C2 below | **A** | See "Recommendation" |

### The candidates

**A. Narrow the aspect's pointcuts so they skip proxies.** One file, `OpenmrsServiceEventAdvice.java`.

```java
@Pointcut("target(org.openmrs.api.OpenmrsService) && !within(org.springframework.aop.SpringProxy+)")
```

- Core's aspect no longer matches the `TransactionProxyFactoryBean` proxies, so it causes no extra proxy. The `isAopProxy` check is no longer needed.
- `&& !target(org.springframework.aop.framework.Advised)` must **not** be used. In Spring 5.3.39 the negation is ignored when deciding which beans to proxy, so the bug remains and service events stop being published, with no error.
- Limit: an aspect defined by a module that matches a core service still causes the extra proxy for that service.

**B. Replace the `@Aspect` with a plain Spring advisor and remove the autoproxy line.** Returns to the proxy setup 2.8.x had.

- Rewrites `OpenmrsServiceEventAdvice`, adds an advisor class, and looks up `EventPublisher` lazily to avoid creating beans too early.
- Has the same limit as A for a module that turns on aspect support itself.
- `master` would still use `@EnableAspectJAutoProxy`, so the branches would differ.

**C. Stop Spring's automatic proxy creator from wrapping `TransactionProxyFactoryBean` proxies, for any aspect.** One new class (a `BeanFactoryPostProcessor`) and one bean definition.

- The only candidate, apart from the rejected C2, that also covers aspects defined by modules.
- Replaces the class of Spring's internal automatic proxy creator at startup.
- An aspect that matches only the service proxy, such as `bean(visitService)`, stops running with no error.

**D. Add module advice to the inner proxy in `ServiceContext`. Rejected.** The extra proxy stays, so code that unwraps a service still gets a proxy instead of the implementation.

**C2. Mark the service definitions as synthetic. Rejected.** It is small, but reportedly turns off all of Spring's post-processing for those beans, not only the wrapping. It also misses services that are not top-level bean definitions. It failed the test for a service a module declares; that test registers its service after startup, so it may not represent a real module.

### Test results

Run with the final test files.

| | No fix | A | B | C | D | C2 |
|---|---|---|---|---|---|---|
| Advice order and transaction (12) | 0 pass | 12 | 12 | 12 | 12 | 11 |
| Finding a service's implementation (2) | 0 pass | 2 | 2 | 2 | 0 | 2 |
| Adding and removing advice (4) | 4 | 4 | 4 | 4 | 4 | 4 |
| Service events (66) | 66 | 66 | 66 | 66 | 66 | 66 |
| `OutboxEventIT` (4) | 4 | 4 | 4 | 4 | 4 | 4 |
| Full `api` suite (6,088 run, 43 skipped) | not run | 0 failures | 0 failures | 0 failures | not run | 1 failure |

The order and implementation tests pass on 2.8.x, so they describe the old behaviour.

### Modules that define aspects

A search of the default branches in the `openmrs` GitHub organization found one module with `@Aspect` classes: https://github.com/openmrs/openmrs-module-auditlogweb

- Its aspects match methods of core services including `PatientService`, `EncounterService`, `ObsService`, `OrderService`, `UserService` and `VisitService`.
- It turns on aspect support in its own `moduleApplicationContext.xml`, so it does not depend on core doing so.
- From reading its source, installing it should cause the extra proxy on those services with A or B, and also on 2.8.x. Only C should prevent that. This has not been tested with the real module.

### Recommendation

**Use A for this ticket.** It restores the 2.8.x order for everything core causes, is the smallest change to newly added code, and should be easy to apply to `master`, which has the same aspect. B gives no practical benefit over A for the modules found. C is the stronger protection, but it goes further than restoring 2.8.x and can silently stop some module aspects, so it is better proposed separately if the maintainers want it.

## Investigation results

- 22 core services are affected: Administration, Alert, Cohort, Concept, Condition, Datatype, Diagnosis, Encounter, Form, HL7, Location, MedicationDispense, Obs, Order, OrderSet, Patient, Person, ProgramWorkflow, Provider, Scheduler, User and Visit. Message, MessageSource and Serialization are not.
- Services that modules declare with `TransactionProxyFactoryBean` are affected too.
- Problems found beyond the ticket:
  - An advisor whose pointcut matches annotations on the implementation class never runs, with no error.
  - Advice is given a proxy as its target instead of the implementation, and unwrapping a service returns another proxy.
  - Required data, such as `voidedBy`, is not set yet when advice runs.

### Not part of this fix

- A service that a module wraps as a bare object, not a Spring bean, publishes no service events. This is so with and without fix A.
- Replacing a service while OpenMRS is running probably loses the advice modules added to it. This was found by reading `ServiceContext.moveAddedAOP`, has not been tested, and is the same in 2.8.x.
- 11 tests in the `web` module failed locally with and without the fixes. The cause is unknown.

### Not verified yet

- Whether `master` is affected
- A module started or stopped while the server is running

---

### Running server

Checked on 2026-12-21 with the reference application's 32 modules and the same database, first with the image's unfixed core and then with this fix. A debugger stopped inside the `patientflags` module's advice and listed its callers.

| Request | Without the fix | With the fix |
|---|---|---|
| Read an encounter without logging in | 401, but the advice ran | 401, and the advice did not run |
| Save an observation as an admin | Saved; advice ran outside the transaction | Saved; advice ran inside the transaction |

All 32 modules started with the fix.

## Steps

### Step 1: Stop core's service event aspect from matching service proxies

**Repo(s):** openmrs-core

**Goal:** Module advice runs after authorization and validation, inside the service's transaction, and service events are published as before.

**Changes:**
- `api/src/main/java/org/openmrs/aop/OpenmrsServiceEventAdvice.java`: add a shared `@Pointcut` that matches `OpenmrsService` implementations but not Spring proxies, use it in all six `@Around` expressions, and remove the `isAopProxy` check.
- Add these tests in `api/src/test/java/org/openmrs/aop/`: `ModuleAdviceOrderTest`, `ServiceProxyTargetTest`, `ModuleAdviceRegistrationTest` and `ServiceEventPublishingTest`.

**Validation:**
- [x] The four new test classes pass with the change
- [x] `ModuleAdviceOrderTest` and `ServiceProxyTargetTest` fail without the change

## Commits

1. `TRUNK-6929: Run module advice after authorization again`

## Verification Coverage

| Domain | Expertise | Criterion | Verification |
|---|---|---|---|
| Spring AOP pointcuts and proxies | high | Module advice runs in its 2.8.x place | automated |
| Spring AOP pointcuts and proxies | high | Service events are published once, inside the transaction | automated |
| Outbox | medium | Outbox events still work | automated (`OutboxEventIT`) |
| OpenMRS modules | medium | OpenMRS starts and works with real modules | manual-described |

## Risks

- A fix could stop service events without any error, which would also stop outbox listeners for them. The new event tests catch this.
- The tests require the part of module advice before `proceed()` to run before the event is published. That is the current order, but nobody has stated that it is intended.
- Modules can define services and aspects in ways core's tests do not cover.

## Test Plan

- [x] Full `api` suite passes: `mvn -pl api -am test`
- [x] `OutboxEventIT` passes: `mvn -pl api -am test -Dtest=OutboxEventIT -Dsurefire.failIfNoSpecifiedTests=false`
- [x] `web` tests have no failures that the base branch does not have: `mvn -pl web -am test`
- [x] Build succeeds: `mvn package -DskipTests`
- [x] Manual verification on a running server with the reference application's modules:
  - [x] OpenMRS and its modules start
  - [x] Module advice runs inside the transaction, after authorization
