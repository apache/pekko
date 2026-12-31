/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements. See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License. You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.apache.pekko.dispatch;

import com.google.common.collect.Lists;
import org.junit.jupiter.api.Test;
import scala.concurrent.Await;
import scala.concurrent.Future;
import scala.concurrent.duration.Duration;
import scala.jdk.javaapi.FutureConverters;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.Collections;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class CompletionStagesTests {
    private final Duration timeout = Duration.create(5, TimeUnit.SECONDS);

    @Test
    @SuppressWarnings("deprecation")
    public void testAsScala() throws Exception {
        final CompletionStage<Integer> successCs = CompletableFuture.completedFuture(42);
        Future<Integer> scalaFuture = CompletionStages.asScala(successCs);
        assertEquals(42, Await.result(scalaFuture, timeout).intValue());
        //failed
        assertThrows(RuntimeException.class, () -> {
            final CompletionStage<Integer> failedCs = CompletableFuture.failedStage(
                new RuntimeException("Simulated failure"));
            Await.result(CompletionStages.asScala(failedCs), timeout);
        });
    }

    @Test
    public void testFind() throws Exception {
        final List<CompletionStage<Integer>> stages = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            stages.add(CompletableFuture.completedFuture(i));
        }
        final CompletionStage<Optional<Integer>> found = CompletionStages.find(stages, i -> i == 3);
        assertEquals(Optional.of(3), found.toCompletableFuture().get(3, TimeUnit.SECONDS));
        final CompletionStage<Optional<Integer>> notFound = CompletionStages.find(stages, i -> i == 42);
        assertEquals(Optional.empty(), notFound.toCompletableFuture().get(3, TimeUnit.SECONDS));
    }

    @Test
    public void testFindWithManyCompletedStages() throws Exception {
        final var stages = IntStream.rangeClosed(1, 10_000).mapToObj(CompletableFuture::completedFuture).toList();
        final var result = CompletionStages.find(stages, i -> i == stages.size());
        assertEquals(Optional.of(stages.size()), result.toCompletableFuture().get(3, TimeUnit.SECONDS));
    }

    @Test
    public void testFoldWithManyCompletedStages() throws Exception {
        final var stages = Collections.nCopies(10_000, CompletableFuture.completedFuture(1));
        assertEquals(stages.size(),
            CompletionStages.fold(0, stages, Integer::sum).toCompletableFuture().get(3, TimeUnit.SECONDS).intValue());
    }

    @Test
    public void testReduceWithManyCompletedStages() throws Exception {
        final var stages = Collections.nCopies(10_000, CompletableFuture.completedFuture(1));
        assertEquals(stages.size(),
            CompletionStages.reduce(stages, Integer::sum).toCompletableFuture().get(3, TimeUnit.SECONDS).intValue());
    }

    @Test
    public void testFindStopsAtFirstMatchInInputOrder() throws Exception {
        final var first = new CompletableFuture<Integer>();
        final var second = CompletableFuture.completedFuture(2);
        final var iterator = List.<CompletionStage<? extends Integer>>of(first, second).iterator();
        final var result = CompletionStages.<Integer>find(() -> iterator, i -> i > 0).toCompletableFuture();

        assertFalse(result.isDone());
        first.complete(1);
        assertEquals(Optional.of(1), result.get(3, TimeUnit.SECONDS));
        assertSame(second, iterator.next());
    }

    @Test
    public void testFoldResumesInInputOrder() throws Exception {
        final var middle = new CompletableFuture<String>();
        final var stages = List.of(CompletableFuture.completedFuture("a"), middle, CompletableFuture.completedFuture("c"));
        final var result = CompletionStages.fold("z", stages, String::concat).toCompletableFuture();

        assertFalse(result.isDone());
        middle.complete("b");
        assertEquals("zabc", result.get(3, TimeUnit.SECONDS));
    }

    @Test
    public void testNestedFoldsAreIndependent() throws Exception {
        final var stages = List.of(CompletableFuture.completedFuture(1));
        final var result = CompletionStages.fold(0, stages, (sum, i) ->
            CompletionStages.fold(sum + i, stages, Integer::sum).toCompletableFuture().get(3, TimeUnit.SECONDS));
        assertEquals(2, result.toCompletableFuture().get(3, TimeUnit.SECONDS).intValue());
    }

    @Test
    public void testReducePropagatesFunctionFailure() {
        final var failure = new IllegalStateException("boom");
        final var stages = List.of(CompletableFuture.completedFuture(1), CompletableFuture.completedFuture(2),
            CompletableFuture.completedFuture(3));
        final CompletionStage<Integer> result = CompletionStages.reduce(stages, (sum, i) -> {
            if (i == 3) throw failure;
            return sum + i;
        });

        final var exception = assertThrows(ExecutionException.class,
            () -> result.toCompletableFuture().get(3, TimeUnit.SECONDS));
        assertSame(failure, exception.getCause());
    }

    @Test
    public void testFindWithManyCompletedStagesThatAreNotCompletableFutures() throws Exception {
        final var stages = IntStream.rangeClosed(1, 100_000).mapToObj(CompletableFuture::completedStage).toList();
        final var result = CompletionStages.find(stages, i -> i == stages.size());
        assertEquals(Optional.of(stages.size()), result.toCompletableFuture().get(3, TimeUnit.SECONDS));
    }

    @Test
    public void testFoldWithManyCompletedStagesThatAreNotCompletableFutures() throws Exception {
        final var stages = Collections.nCopies(100_000, CompletableFuture.completedStage(1));
        assertEquals(stages.size(),
            CompletionStages.fold(0, stages, Integer::sum).toCompletableFuture().get(3, TimeUnit.SECONDS).intValue());
    }

    @Test
    public void testReduceWithManyCompletedStagesThatAreNotCompletableFutures() throws Exception {
        final var stages = Collections.nCopies(100_000, CompletableFuture.completedStage(1));
        assertEquals(stages.size(),
            CompletionStages.reduce(stages, Integer::sum).toCompletableFuture().get(3, TimeUnit.SECONDS).intValue());
    }

    // toCompletableFuture is optional for a CompletionStage: this one only offers the other methods, which makes
    // it a stage whose value can only be had from a callback, also when it is already completed
    @SuppressWarnings("unchecked")
    private static <T> CompletionStage<T> withoutToCompletableFuture(final CompletionStage<T> stage) {
        return (CompletionStage<T>) Proxy.newProxyInstance(CompletionStage.class.getClassLoader(),
            new Class<?>[] {CompletionStage.class}, (proxy, method, args) -> {
                if (method.getName().equals("toCompletableFuture")) {
                    throw new UnsupportedOperationException();
                }
                try {
                    return method.invoke(stage, args);
                } catch (InvocationTargetException e) {
                    throw e.getCause();
                }
            });
    }

    @Test
    public void testManyCompletedStagesWithoutToCompletableFuture() throws Exception {
        final var expected = IntStream.range(0, 30_000).boxed().toList();
        final var stages =
            expected.stream().map(i -> withoutToCompletableFuture(CompletableFuture.completedFuture(i))).toList();

        assertEquals(Optional.of(expected.size() - 1), CompletionStages.<Integer>find(stages,
            i -> i == expected.size() - 1).toCompletableFuture().get(10, TimeUnit.SECONDS));
        assertEquals(expected.size(), CompletionStages.<Integer, Integer>fold(0, stages,
            (count, i) -> count + 1).toCompletableFuture().get(10, TimeUnit.SECONDS).intValue());
        assertEquals(expected.size() - 1, CompletionStages.<Integer, Integer>reduce(stages,
            Math::max).toCompletableFuture().get(10, TimeUnit.SECONDS).intValue());
        assertEquals(expected,
            CompletionStages.<Integer>sequence(stages, null).toCompletableFuture().get(10, TimeUnit.SECONDS));
    }

    @Test
    public void testPendingAndFailedStagesWithoutToCompletableFuture() throws Exception {
        final var failure = new IllegalStateException("boom");
        final var pending = new CompletableFuture<Integer>();
        final var stages = List.of(withoutToCompletableFuture(CompletableFuture.completedFuture(1)),
            withoutToCompletableFuture(pending), withoutToCompletableFuture(CompletableFuture.completedFuture(3)));
        final var sequenced = CompletionStages.<Integer>sequence(stages, null);
        assertFalse(sequenced.toCompletableFuture().isDone());
        pending.complete(2);
        assertEquals(List.of(1, 2, 3), sequenced.toCompletableFuture().get(3, TimeUnit.SECONDS));

        final var failed = CompletionStages.<Integer, Integer>fold(0, List.of(stages.get(0),
            withoutToCompletableFuture(CompletableFuture.<Integer>failedFuture(failure))), Integer::sum);
        final var seen = failureSeenByDependent(failed);
        assertInstanceOf(CompletionException.class, seen);
        assertSame(failure, seen.getCause());
    }

    @Test
    public void testFoldWithStagesCompletedByAnotherThread() throws Exception {
        final var expected = IntStream.range(0, 30_000).boxed().toList();
        final var pending = new ArrayList<CompletableFuture<Integer>>();
        final var stages = new ArrayList<CompletionStage<Integer>>();
        for (final Integer i : expected) {
            if (i % 3 == 0) {
                stages.add(CompletableFuture.completedFuture(i));
            } else if (i % 3 == 1) {
                stages.add(CompletableFuture.completedStage(i));
            } else {
                final var stage = new CompletableFuture<Integer>();
                pending.add(stage);
                stages.add(stage);
            }
        }
        final var executor = Executors.newSingleThreadExecutor();
        try {
            // not coordinated with the fold on purpose: a stage may be completed before the fold reaches it,
            // while the fold registers with it, or after the fold has returned to its caller
            executor.execute(() -> {
                for (int i = 0; i < pending.size(); i++) {
                    pending.get(i).complete(3 * i + 2);
                }
            });
            final CompletionStage<List<Integer>> result =
                CompletionStages.fold(new ArrayList<>(), stages, (list, i) -> {
                    list.add(i);
                    return list;
                });
            assertEquals(expected, result.toCompletableFuture().get(10, TimeUnit.SECONDS));
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    public void testFindAndReduceWithStagesCompletedByAnotherThread() throws Exception {
        final var pending = IntStream.range(0, 10_000).mapToObj(i -> new CompletableFuture<Integer>()).toList();
        final var found = CompletionStages.<Integer>find(pending, i -> i == pending.size() - 1);
        final var reduced = CompletionStages.<Integer, Integer>reduce(pending, Integer::sum);
        assertFalse(found.toCompletableFuture().isDone());
        assertFalse(reduced.toCompletableFuture().isDone());

        final var executor = Executors.newSingleThreadExecutor();
        try {
            executor.execute(() -> {
                for (int i = 0; i < pending.size(); i++) {
                    pending.get(i).complete(i);
                }
            });
            assertEquals(Optional.of(pending.size() - 1), found.toCompletableFuture().get(10, TimeUnit.SECONDS));
            assertEquals(pending.size() * (pending.size() - 1) / 2,
                reduced.toCompletableFuture().get(10, TimeUnit.SECONDS).intValue());
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    public void testFoldRunsFunctionOnCallerThreadForCompletedStagesAndOnCompletingThreadOtherwise()
        throws Exception {
        final var pending = new CompletableFuture<Integer>();
        // the third kind is what the Java API of Pekko returns: by default it runs callbacks on the common pool
        final List<CompletionStage<Integer>> stages = List.of(
            CompletableFuture.completedFuture(1), CompletableFuture.completedStage(2),
            FutureConverters.asJava(Future.successful(3)), withoutToCompletableFuture(CompletableFuture.completedFuture(4)),
            pending,
            CompletableFuture.completedFuture(6), CompletableFuture.completedStage(7),
            FutureConverters.asJava(Future.successful(8)), withoutToCompletableFuture(CompletableFuture.completedFuture(9)));
        final CompletionStage<List<Thread>> result =
            CompletionStages.fold(new ArrayList<>(), stages, (threads, i) -> {
                threads.add(Thread.currentThread());
                return threads;
            });
        assertFalse(result.toCompletableFuture().isDone());

        final var completer = new Thread(() -> pending.complete(5));
        completer.start();
        completer.join(3000);

        final var caller = Thread.currentThread();
        assertEquals(
            List.of(caller, caller, caller, caller, completer, completer, completer, completer, completer),
            result.toCompletableFuture().get(3, TimeUnit.SECONDS));
    }

    @Test
    public void testFoldAdvancesIteratorOnlyAfterPreviousStage() throws Exception {
        final var first = new CompletableFuture<Integer>();
        final var iterator =
            List.<CompletionStage<? extends Integer>>of(first, CompletableFuture.completedFuture(2)).iterator();
        final var result = CompletionStages.<Integer, Integer>fold(0, () -> iterator, Integer::sum);

        assertTrue(iterator.hasNext());
        first.complete(1);
        assertFalse(iterator.hasNext());
        assertEquals(3, result.toCompletableFuture().get(3, TimeUnit.SECONDS).intValue());
    }

    @Test
    public void testFindFoldAndReduceStopWhenTheResultIsCancelled() {
        final var calls = new AtomicInteger();
        final List<Function<Iterable<CompletionStage<Integer>>, CompletionStage<?>>> operations = List.of(
            stages -> CompletionStages.find(stages, i -> {
                calls.incrementAndGet();
                return false;
            }),
            stages -> CompletionStages.<Integer, Integer>fold(0, stages, (sum, i) -> {
                calls.incrementAndGet();
                return sum + i;
            }),
            stages -> CompletionStages.<Integer, Integer>reduce(stages, (sum, i) -> {
                calls.incrementAndGet();
                return sum + i;
            }));

        for (final var operation : operations) {
            // the result is cancelled while the first stage is awaited, and then while the second one is
            for (int awaited = 0; awaited < 2; awaited++) {
                final var stages = IntStream.range(0, 3).mapToObj(i -> new CompletableFuture<Integer>()).toList();
                final var iterator = List.<CompletionStage<Integer>>copyOf(stages).iterator();
                final var result = operation.apply(() -> iterator);
                for (int i = 0; i < awaited; i++) {
                    stages.get(i).complete(i);
                }
                calls.set(0);
                result.toCompletableFuture().cancel(false);
                stages.get(awaited).complete(awaited);

                assertEquals(0, calls.get());
                assertSame(stages.get(awaited + 1), iterator.next());
            }
        }
    }

    @Test
    public void testFindFoldAndReduceStopWhenTheResultIsCancelledDuringARunOfCompletedStages() {
        final var calls = new AtomicInteger();
        final var result = new AtomicReference<CompletionStage<?>>();
        final Runnable cancelResult = () -> {
            calls.incrementAndGet();
            result.get().toCompletableFuture().cancel(false);
        };
        final List<Function<Iterable<CompletionStage<Integer>>, CompletionStage<?>>> operations = List.of(
            stages -> CompletionStages.find(stages, i -> {
                cancelResult.run();
                return false;
            }),
            stages -> CompletionStages.<Integer, Integer>fold(0, stages, (sum, i) -> {
                cancelResult.run();
                return sum + i;
            }),
            stages -> CompletionStages.<Integer, Integer>reduce(stages, (sum, i) -> {
                cancelResult.run();
                return sum + i;
            }));

        for (final var operation : operations) {
            calls.set(0);
            // the first stage is pending, so that the result is known before the function is called
            final var first = new CompletableFuture<Integer>();
            result.set(operation.apply(List.of(
                first,
                CompletableFuture.completedFuture(1),
                CompletableFuture.completedFuture(2),
                CompletableFuture.completedFuture(3))));
            first.complete(0);

            assertEquals(1, calls.get());
            assertTrue(result.get().toCompletableFuture().isCancelled());
        }
    }

    @Test
    public void testReduceOfSingleStageDoesNotApplyFunction() throws Exception {
        final CompletionStage<Integer> result =
            CompletionStages.reduce(List.of(CompletableFuture.completedFuture(1)), (sum, i) -> {
                throw new AssertionError("not expected to be called");
            });
        assertEquals(1, result.toCompletableFuture().get(3, TimeUnit.SECONDS).intValue());
    }

    // a dependent stage must see the failure in the shape the composing methods of CompletableFuture give it
    private static Throwable failureSeenByDependent(final CompletionStage<?> stage) throws Exception {
        final var seen = new CompletableFuture<Throwable>();
        stage.whenComplete((value, failure) -> seen.complete(failure));
        return seen.get(3, TimeUnit.SECONDS);
    }

    private static List<CompletionStage<?>> findFoldAndReduce(final List<CompletionStage<Integer>> stages) {
        return List.of(
            CompletionStages.find(stages, i -> false),
            CompletionStages.fold(0, stages, Integer::sum),
            CompletionStages.<Integer, Integer>reduce(stages, Integer::sum));
    }

    @Test
    public void testFailedStageIsSeenAsCompletionException() throws Exception {
        final var failure = new IllegalStateException("boom");
        final List<CompletionStage<Integer>> failedStages = List.of(CompletableFuture.failedFuture(failure),
            CompletableFuture.failedStage(failure), new CompletableFuture<>());

        for (final var failed : failedStages) {
            final var results = findFoldAndReduce(List.of(CompletableFuture.completedFuture(1), failed));
            // only has an effect on the stage that is still pending, which fails after the calls above
            failed.toCompletableFuture().completeExceptionally(failure);
            for (final var result : results) {
                final var seen = failureSeenByDependent(result);
                assertInstanceOf(CompletionException.class, seen);
                assertSame(failure, seen.getCause());
            }
        }
    }

    @Test
    public void testCompletionExceptionOfFailedStageIsKept() throws Exception {
        final var failure = new CompletionException(new IllegalStateException("boom"));
        final List<CompletionStage<Integer>> failedStages =
            List.of(CompletableFuture.failedFuture(failure), CompletableFuture.failedStage(failure));

        for (final var failed : failedStages) {
            for (final var result : findFoldAndReduce(List.of(CompletableFuture.completedFuture(1), failed))) {
                assertSame(failure, failureSeenByDependent(result));
            }
        }
    }

    @Test
    public void testFunctionFailureIsSeenAsCompletionException() throws Exception {
        final var failure = new IllegalStateException("boom");
        final List<Function<Integer, CompletionStage<Integer>>> kinds =
            List.of(CompletableFuture::completedFuture, CompletableFuture::completedStage);

        for (final var kind : kinds) {
            final var stages = List.of(kind.apply(1), kind.apply(2));
            final List<CompletionStage<?>> results = List.of(
                CompletionStages.find(stages, i -> {
                    throw failure;
                }),
                CompletionStages.fold(0, stages, (sum, i) -> {
                    throw failure;
                }),
                CompletionStages.<Integer, Integer>reduce(stages, (sum, i) -> {
                    throw failure;
                }));
            for (final var result : results) {
                final var seen = failureSeenByDependent(result);
                assertInstanceOf(CompletionException.class, seen);
                assertSame(failure, seen.getCause());
            }
        }
    }

    @Test
    public void testFirstCompletedOf() throws Exception {
        final List<CompletionStage<Integer>> stages = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            stages.add(new CompletableFuture<>());
        }
        ForkJoinPool.commonPool().submit(() -> {
            try {
                Thread.sleep(200);
            } catch (InterruptedException e) {
                //ignore
            }
            ((CompletableFuture<Integer>) stages.get(3)).complete(42);
        });
        final CompletionStage<Integer> first = CompletionStages.firstCompletedOf(stages);
        assertEquals(42, first.toCompletableFuture().get(3, TimeUnit.SECONDS).intValue());
    }

    @Test
    public void testFold() throws Exception {
        final List<CompletionStage<Integer>> stages = new ArrayList<>();
        for (int i = 1; i <= 5; i++) {
            stages.add(CompletableFuture.completedFuture(i));
        }
        final CompletionStage<Integer> folded = CompletionStages.fold(0, stages, Integer::sum);
        assertEquals(15, folded.toCompletableFuture().get(3, TimeUnit.SECONDS).intValue());
    }

    @Test
    public void testReduce() throws Exception {
        final List<CompletionStage<Integer>> stages = new ArrayList<>();
        for (int i = 1; i <= 5; i++) {
            stages.add(CompletableFuture.completedFuture(i));
        }
        final CompletionStage<Integer> reduced = CompletionStages.reduce(stages, Integer::sum);
        assertEquals(15, reduced.toCompletableFuture().get(3, TimeUnit.SECONDS).intValue());
        //reduce empty list
        final List<CompletionStage<Integer>> empty = new ArrayList<>();
        final CompletionStage<Integer> reducedEmpty = CompletionStages.reduce(empty, Integer::sum);
        try {
            reducedEmpty.toCompletableFuture().get(3, TimeUnit.SECONDS);
        } catch (Exception e) {
            assertInstanceOf(NoSuchElementException.class, e.getCause());
            assertEquals("reduce of an empty iterable of CompletionStages", e.getCause().getMessage());
        }
    }

    @Test
    public void testSequence() throws Exception {
        testSequence0(null);
        testSequence0(ForkJoinPool.commonPool());
    }

    private void testSequence0(final Executor executor) throws Exception {
        final List<CompletionStage<Integer>> stages = new ArrayList<>();
        for (int i = 1; i <= 5; i++) {
            stages.add(CompletableFuture.completedFuture(i));
        }
        final CompletionStage<List<Integer>> sequenced = CompletionStages.sequence(stages, executor);
        assertEquals(Lists.newArrayList(1, 2, 3, 4, 5),
            sequenced.toCompletableFuture().get(3, TimeUnit.SECONDS));
        //sequence empty list
        final List<CompletionStage<Integer>> empty = new ArrayList<>();
        final CompletionStage<List<Integer>> sequencedEmpty = CompletionStages.sequence(empty, executor);
        assertEquals(Collections.emptyList(), sequencedEmpty.toCompletableFuture().get(3, TimeUnit.SECONDS));
    }

    @Test
    public void testSequenceWithManyCompletedStages() throws Exception {
        final var expected = IntStream.range(0, 100_000).boxed().toList();
        final List<Function<Integer, CompletionStage<Integer>>> kinds =
            List.of(CompletableFuture::completedFuture, CompletableFuture::completedStage);

        for (final var kind : kinds) {
            final var stages = expected.stream().map(kind).toList();
            assertEquals(expected,
                CompletionStages.sequence(stages, null).toCompletableFuture().get(3, TimeUnit.SECONDS));
            assertEquals(expected,
                CompletionStages.traverse(expected, kind::apply, null).toCompletableFuture().get(3, TimeUnit.SECONDS));
        }
    }

    @Test
    public void testSequenceKeepsInputOrderWhenStagesCompleteInAnotherOrder() throws Exception {
        final var expected = IntStream.range(0, 10_000).boxed().toList();
        final var stages = expected.stream().map(i -> new CompletableFuture<Integer>()).toList();
        final var result = CompletionStages.sequence(stages, null);
        assertFalse(result.toCompletableFuture().isDone());

        final var executor = Executors.newSingleThreadExecutor();
        try {
            executor.execute(() -> {
                for (int i = stages.size() - 1; i >= 0; i--) {
                    stages.get(i).complete(i);
                }
            });
            assertEquals(expected, result.toCompletableFuture().get(10, TimeUnit.SECONDS));
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    public void testSequenceWithStagesCompletedByAnotherThread() throws Exception {
        final var expected = IntStream.range(0, 30_000).boxed().toList();
        final var pending = new ArrayList<CompletableFuture<Integer>>();
        final var stages = new ArrayList<CompletionStage<Integer>>();
        for (final Integer i : expected) {
            if (i % 3 == 0) {
                stages.add(CompletableFuture.completedFuture(i));
            } else if (i % 3 == 1) {
                stages.add(CompletableFuture.completedStage(i));
            } else {
                final var stage = new CompletableFuture<Integer>();
                pending.add(stage);
                stages.add(stage);
            }
        }
        final var executor = Executors.newSingleThreadExecutor();
        try {
            // not coordinated with the call on purpose, as in testFoldWithStagesCompletedByAnotherThread
            executor.execute(() -> {
                for (int i = 0; i < pending.size(); i++) {
                    pending.get(i).complete(3 * i + 2);
                }
            });
            final var result = CompletionStages.sequence(stages, null);
            assertEquals(expected, result.toCompletableFuture().get(10, TimeUnit.SECONDS));
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    public void testSequenceTakesAllStagesBeforeItReturns() throws Exception {
        final var first = new CompletableFuture<Integer>();
        final var iterator =
            List.<CompletionStage<? extends Integer>>of(first, CompletableFuture.completedFuture(2)).iterator();
        final var result = CompletionStages.<Integer>sequence(() -> iterator, null);

        assertFalse(iterator.hasNext());
        assertFalse(result.toCompletableFuture().isDone());
        first.complete(1);
        assertEquals(List.of(1, 2), result.toCompletableFuture().get(3, TimeUnit.SECONDS));
    }

    @Test
    public void testTraverseAppliesFunctionToAllElementsBeforeItReturns() throws Exception {
        final var stages = List.of(new CompletableFuture<String>(), new CompletableFuture<String>());
        final var applied = new AtomicInteger();
        final var result = CompletionStages.<Integer, String>traverse(List.of(0, 1), i -> {
            applied.incrementAndGet();
            return stages.get(i);
        }, null);

        assertEquals(2, applied.get());
        assertFalse(result.toCompletableFuture().isDone());
        stages.get(1).complete("b");
        stages.get(0).complete("a");
        assertEquals(List.of("a", "b"), result.toCompletableFuture().get(3, TimeUnit.SECONDS));
    }

    @Test
    public void testSequenceFailsAfterLastStageWithFirstFailureInInputOrder() throws Exception {
        final var firstFailure = new IllegalStateException("first");
        final var secondFailure = new IllegalStateException("second");
        final var first = new CompletableFuture<Integer>();
        final var second = new CompletableFuture<Integer>();
        final var third = new CompletableFuture<Integer>();
        final var result = CompletionStages.sequence(
            List.of(CompletableFuture.completedFuture(0), first, second, third, CompletableFuture.completedStage(4)),
            null);

        second.completeExceptionally(secondFailure);
        first.completeExceptionally(firstFailure);
        assertFalse(result.toCompletableFuture().isDone());
        third.complete(3);

        final var seen = failureSeenByDependent(result);
        assertInstanceOf(CompletionException.class, seen);
        assertSame(firstFailure, seen.getCause());
    }

    @Test
    public void testSequenceWithStageThatFailedBeforeTheCall() throws Exception {
        final var failure = new IllegalStateException("boom");
        final List<CompletionStage<Integer>> failedStages =
            List.of(CompletableFuture.failedFuture(failure), CompletableFuture.failedStage(failure));

        for (final var failed : failedStages) {
            final var seen = failureSeenByDependent(CompletionStages.sequence(
                List.of(CompletableFuture.completedFuture(1), failed, CompletableFuture.completedFuture(3)), null));
            assertInstanceOf(CompletionException.class, seen);
            assertSame(failure, seen.getCause());
        }
    }

    @Test
    public void testSequenceWithManyFailedStages() throws Exception {
        // a failed stage is not read directly: each of these calls back while the callback is registered
        final var failures = IntStream.range(0, 30_000).mapToObj(i -> new IllegalStateException("boom")).toList();
        final var stages = failures.stream().map(CompletableFuture::<Integer>failedFuture).toList();

        final var seen = failureSeenByDependent(CompletionStages.sequence(stages, null));
        assertInstanceOf(CompletionException.class, seen);
        assertSame(failures.get(0), seen.getCause());
    }

    @Test
    public void testSequenceCompletesItsResultOnTheExecutor() throws Exception {
        final var tasks = new ArrayDeque<Runnable>();
        final var stages = List.of(CompletableFuture.completedFuture(1), CompletableFuture.completedStage(2));

        final var sequenced = CompletionStages.sequence(stages, tasks::add);
        assertFalse(sequenced.toCompletableFuture().isDone());
        assertEquals(1, tasks.size());
        tasks.remove().run();
        assertEquals(List.of(1, 2), sequenced.toCompletableFuture().get(3, TimeUnit.SECONDS));

        final var failure = new IllegalStateException("boom");
        final var failed = CompletionStages.sequence(
            List.of(CompletableFuture.completedFuture(1), CompletableFuture.<Integer>failedFuture(failure)), tasks::add);
        assertFalse(failed.toCompletableFuture().isDone());
        assertEquals(1, tasks.size());
        tasks.remove().run();
        assertSame(failure, failureSeenByDependent(failed).getCause());
    }

    @Test
    public void testSequenceFailsWhenTheExecutorRejectsTheTask() throws Exception {
        final var rejection = new RejectedExecutionException("rejected");
        final var result = CompletionStages.sequence(List.of(CompletableFuture.completedFuture(1)), task -> {
            throw rejection;
        });
        final var seen = failureSeenByDependent(result);
        assertInstanceOf(CompletionException.class, seen);
        assertSame(rejection, seen.getCause());
    }

    @Test
    public void testSequenceKeepsTheFailureOfAStageWhenTheExecutorRejectsTheTask() throws Exception {
        final var failure = new IllegalStateException("boom");
        final var pending = new CompletableFuture<Integer>();
        // one stage failed before the call, the other one fails after it
        for (final var failed : List.of(CompletableFuture.<Integer>failedFuture(failure), pending)) {
            final var result =
                CompletionStages.sequence(List.of(CompletableFuture.completedFuture(1), failed), task -> {
                    throw new RejectedExecutionException("rejected");
                });
            // only has an effect on the stage that is still pending
            failed.completeExceptionally(failure);
            final var seen = failureSeenByDependent(result);
            assertInstanceOf(CompletionException.class, seen);
            assertSame(failure, seen.getCause());
        }
    }

    @Test
    public void testSequenceKeepsTheFailureOfAStageWhenTheExecutorThrowsAnyNonFatalException() throws Exception {
        final var failure = new IllegalStateException("boom");
        final var pending = new CompletableFuture<Integer>();
        // one stage failed before the call, the other one fails after it
        for (final var failed : List.of(CompletableFuture.<Integer>failedFuture(failure), pending)) {
            final var result =
                CompletionStages.sequence(List.of(CompletableFuture.completedFuture(1), failed), task -> {
                    throw new UnsupportedOperationException("not a rejection");
                });
            // only has an effect on the stage that is still pending
            failed.completeExceptionally(failure);
            final var seen = failureSeenByDependent(result);
            assertInstanceOf(CompletionException.class, seen);
            assertSame(failure, seen.getCause());
        }
    }

    @Test
    public void testSequenceUsesTheExecutorOnceWhenAnotherThreadCompletesTheStage() throws Exception {
        final var completer = Executors.newSingleThreadExecutor();
        try {
            for (int round = 0; round < 50_000; round++) {
                final var tasks = new AtomicInteger();
                final var pending = new CompletableFuture<Integer>();
                final var started = new AtomicInteger();
                // the stage is completed at about the time the call stops waiting for it and returns
                final var completed = completer.submit(() -> {
                    started.set(1);
                    while (pending.getNumberOfDependents() == 0) Thread.onSpinWait();
                    pending.complete(1);
                });
                while (started.get() == 0) Thread.onSpinWait();
                final var result = CompletionStages.sequence(List.of(pending), task -> {
                    tasks.incrementAndGet();
                    task.run();
                });
                completed.get(3, TimeUnit.SECONDS);
                assertEquals(List.of(1), result.toCompletableFuture().get(3, TimeUnit.SECONDS));
                assertEquals(1, tasks.get());
            }
        } finally {
            completer.shutdownNow();
        }
    }

    @Test
    public void testSequenceDoesNotUseTheExecutorWhenTheResultIsCancelled() {
        final var tasks = new ArrayDeque<Runnable>();
        final var pending = new CompletableFuture<Integer>();
        final var result = CompletionStages.sequence(List.of(pending), tasks::add);

        result.toCompletableFuture().cancel(false);
        pending.complete(1);
        assertTrue(tasks.isEmpty());
    }

    @Test
    public void testSequenceAndTraverseRejectNullStage() {
        final var stages = Arrays.<CompletionStage<Integer>>asList(CompletableFuture.completedFuture(1), null);
        assertThrows(NullPointerException.class, () -> CompletionStages.sequence(stages, null));
        assertThrows(NullPointerException.class,
            () -> CompletionStages.<Integer, Integer>traverse(List.of(1), i -> null, null));
    }

    @Test
    public void testTraverse() throws Exception {
        testTraverse0(null);
        testTraverse0(ForkJoinPool.commonPool());
    }

    private void testTraverse0(final Executor executor) throws Exception {
        final List<Integer> values = List.of(1, 2, 3, 4, 5);
        final CompletionStage<List<Integer>> traversed = CompletionStages.traverse(values,
            CompletableFuture::completedFuture, executor);
        assertEquals(Lists.newArrayList(1, 2, 3, 4, 5),
            traversed.toCompletableFuture().get(3, TimeUnit.SECONDS));
        //traverse empty list
        final List<Integer> empty = Collections.emptyList();
        final CompletionStage<List<Integer>> traversedEmpty = CompletionStages.traverse(empty,
            CompletableFuture::completedFuture, executor);
        assertEquals(Collections.emptyList(), traversedEmpty.toCompletableFuture().get(3, TimeUnit.SECONDS));
    }

    // Long enough to overflow the stack if completing one result ran the next call of the chain on top of it.
    private static final int CHAIN_LENGTH = 100_000;

    // One link of a chain per operation: each takes a stage, passes it to the operation in most cases together
    // with a completed stage, and gives a stage of the same value.
    private static Map<String, Function<CompletionStage<Integer>, CompletionStage<Integer>>> chainLinks() {
        final var zero = CompletableFuture.completedFuture(0);
        final Executor sameThread = Runnable::run;
        final var links = new LinkedHashMap<String, Function<CompletionStage<Integer>, CompletionStage<Integer>>>();
        links.put("find", stage ->
            CompletionStages.<Integer>find(List.of(stage, zero), i -> true).thenApply(Optional::get));
        links.put("firstCompletedOf", stage -> CompletionStages.<Integer>firstCompletedOf(List.of(stage)));
        links.put("fold", stage -> CompletionStages.<Integer, Integer>fold(0, List.of(stage, zero), Integer::sum));
        links.put("fold, pending stage last", stage ->
            CompletionStages.<Integer, Integer>fold(0, List.of(zero, stage), Integer::sum));
        links.put("reduce", stage -> CompletionStages.<Integer, Integer>reduce(List.of(stage, zero), Integer::sum));
        links.put("sequence", stage ->
            CompletionStages.<Integer>sequence(List.of(stage, zero), null).thenApply(list -> list.get(0)));
        links.put("sequence with an executor", stage ->
            CompletionStages.<Integer>sequence(List.of(stage, zero), sameThread).thenApply(list -> list.get(0)));
        links.put("traverse", stage -> CompletionStages.<CompletionStage<Integer>, Integer>traverse(
            List.of(stage, zero), s -> s, null).thenApply(list -> list.get(0)));
        links.put("traverse with an executor", stage -> CompletionStages.<CompletionStage<Integer>, Integer>traverse(
            List.of(stage, zero), s -> s, sameThread).thenApply(list -> list.get(0)));
        return links;
    }

    private static CompletableFuture<Integer> chain(final CompletionStage<Integer> first, final int length,
        final List<Function<CompletionStage<Integer>, CompletionStage<Integer>>> links) {
        CompletionStage<Integer> result = first;
        for (int i = 0; i < length; i++) {
            result = links.get(i % links.size()).apply(result);
        }
        return result.toCompletableFuture();
    }

    private static void assertChainSucceeds(final String name,
        final List<Function<CompletionStage<Integer>, CompletionStage<Integer>>> links) throws Exception {
        final var first = new CompletableFuture<Integer>();
        final var result = chain(first, CHAIN_LENGTH, links);
        assertFalse(result.isDone(), name);
        first.complete(42);
        assertEquals(42, result.get(10, TimeUnit.SECONDS).intValue(), name);
    }

    @Test
    public void testLongChainsOfCalls() throws Exception {
        for (final var entry : chainLinks().entrySet()) {
            assertChainSucceeds(entry.getKey(), List.of(entry.getValue()));
        }
    }

    @Test
    public void testLongChainsOfCallsOnASmallStack() throws Exception {
        for (final var entry : chainLinks().entrySet()) {
            final var first = new CompletableFuture<Integer>();
            final var result = chain(first, CHAIN_LENGTH, List.of(entry.getValue()));
            // 1 MB is the usual default for a 64-bit JVM, some of which is left for the code of the user
            final var completer = new Thread(null, () -> first.complete(42), "small-stack", 768 * 1024);
            completer.start();
            assertEquals(42, result.get(10, TimeUnit.SECONDS).intValue(), entry.getKey());
        }
    }

    @Test
    public void testLongChainOfDifferentCalls() throws Exception {
        assertChainSucceeds("all", List.copyOf(chainLinks().values()));
    }

    @Test
    public void testLongChainOfReduceAppliesEveryFunction() throws Exception {
        // the reproducer of #4633
        final var first = new CompletableFuture<Integer>();
        final var one = CompletableFuture.completedFuture(1);
        CompletionStage<Integer> result = first;
        for (int i = 0; i < CHAIN_LENGTH; i++) {
            result = CompletionStages.<Integer, Integer>reduce(List.of(result, one), Integer::sum);
        }
        first.complete(0);
        assertEquals(CHAIN_LENGTH, result.toCompletableFuture().get(3, TimeUnit.SECONDS).intValue());
    }

    @Test
    public void testLongChainsOfCallsPropagateFailure() throws Exception {
        for (final var entry : chainLinks().entrySet()) {
            final var failure = new IllegalStateException("boom");
            final var first = new CompletableFuture<Integer>();
            final var result = chain(first, CHAIN_LENGTH, List.of(entry.getValue()));
            first.completeExceptionally(failure);
            final var exception = assertThrows(ExecutionException.class, () -> result.get(10, TimeUnit.SECONDS));
            assertSame(failure, exception.getCause(), entry.getKey());
        }
    }

    @Test
    public void testLongChainsOfCallsPropagateFunctionFailure() throws Exception {
        final var failure = new IllegalStateException("boom");
        final var first = new CompletableFuture<Integer>();
        final var failing = CompletionStages.<Integer, Integer>fold(0, List.of(first), (sum, i) -> {
            throw failure;
        });
        final var result = chain(failing, CHAIN_LENGTH, List.copyOf(chainLinks().values()));
        first.complete(1);
        final var exception = assertThrows(ExecutionException.class, () -> result.get(3, TimeUnit.SECONDS));
        assertSame(failure, exception.getCause());
    }

    @Test
    public void testLongChainsOfCallsThroughOtherKindsOfStages() throws Exception {
        // what is between two calls is not always the plain CompletableFuture that the first of them returned
        final Map<String, Function<CompletionStage<Integer>, CompletionStage<Integer>>> kinds = Map.of(
            "thenApply", stage -> stage.thenApply(i -> i),
            "minimalCompletionStage", stage -> stage.toCompletableFuture().minimalCompletionStage(),
            "without toCompletableFuture", CompletionStagesTests::withoutToCompletableFuture);
        for (final var kind : kinds.entrySet()) {
            for (final var link : chainLinks().entrySet()) {
                final var first = new CompletableFuture<Integer>();
                CompletionStage<Integer> stage = first;
                for (int i = 0; i < 20_000; i++) {
                    stage = link.getValue().apply(kind.getValue().apply(stage));
                }
                first.complete(42);
                assertEquals(42, stage.toCompletableFuture().get(10, TimeUnit.SECONDS).intValue(),
                    link.getKey() + " with " + kind.getKey());
            }
        }
    }

    @Test
    public void testLongChainWithSeveralDependentsPerCall() throws Exception {
        final var first = new CompletableFuture<Integer>();
        final var one = CompletableFuture.completedFuture(1);
        final var calls = new CountDownLatch(2 * CHAIN_LENGTH);
        CompletionStage<Integer> result = first;
        for (int i = 0; i < CHAIN_LENGTH; i++) {
            result.whenComplete((value, failure) -> calls.countDown());
            result = CompletionStages.<Integer, Integer>fold(0, List.of(result, one), Integer::sum);
            result.whenComplete((value, failure) -> calls.countDown());
        }
        first.complete(0);
        assertEquals(CHAIN_LENGTH, result.toCompletableFuture().get(10, TimeUnit.SECONDS).intValue());
        assertTrue(calls.await(10, TimeUnit.SECONDS));
    }

    @Test
    public void testLongChainWhileAnotherThreadCompletesIt() throws Exception {
        final var links = List.copyOf(chainLinks().values());
        final var executor = Executors.newSingleThreadExecutor();
        try {
            for (int round = 0; round < 10; round++) {
                final var first = new CompletableFuture<Integer>();
                // not coordinated with the calls on purpose: the chain is completed while it is still being built
                executor.execute(() -> first.complete(42));
                assertEquals(42, chain(first, CHAIN_LENGTH, links).get(10, TimeUnit.SECONDS).intValue());
            }
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    public void testShortChainIsCompletedByTheThreadThatCompletesTheFirstStage() {
        final var first = new CompletableFuture<Integer>();
        final var links = List.copyOf(chainLinks().values());
        final var completer = chain(first, 2 * links.size(), links).thenApply(i -> Thread.currentThread());
        first.complete(42);
        assertTrue(completer.isDone());
        assertSame(Thread.currentThread(), completer.join());
    }

    @Test
    public void testCallbackAnywhereInAChainCanWaitForCallsOfItsOwn() throws Exception {
        final var links = chainLinks();
        // at every depth, as how a result is completed depends on how many completions it is nested in
        for (int length = 0; length < 300; length++) {
            for (final var entry : links.entrySet()) {
                final var first = new CompletableFuture<Integer>();
                // a callback of the user, which completes what it waits for on the thread it runs on
                final var waiting = chain(first, length, List.of(links.get("reduce"))).thenApply(i -> {
                    final var pending = new CompletableFuture<Integer>();
                    final var inner = entry.getValue().apply(pending).thenApply(j -> j + 1).toCompletableFuture();
                    pending.complete(i);
                    return inner.orTimeout(3, TimeUnit.SECONDS).join();
                });
                first.complete(1);
                assertEquals(2, waiting.get(10, TimeUnit.SECONDS).intValue(), entry.getKey() + " at " + length);
            }
        }
    }

    @Test
    public void testFunctionInLongChainCanWaitForCallsOfItsOwn() throws Exception {
        final var links = chainLinks();
        final var first = new CompletableFuture<Integer>();
        // the function runs far down the chain, and completes what it waits for on the thread it runs on
        final var waiting = CompletionStages.<Integer, Integer>fold(0,
            List.of(chain(first, 1000, List.copyOf(links.values()))), (sum, i) -> {
                int total = sum;
                for (final var link : links.values()) {
                    final var pending = new CompletableFuture<Integer>();
                    final var inner = link.apply(pending).toCompletableFuture();
                    pending.complete(i);
                    total += inner.get(3, TimeUnit.SECONDS);
                    total += link.apply(CompletableFuture.completedFuture(i)).toCompletableFuture()
                        .get(3, TimeUnit.SECONDS);
                }
                return total;
            });
        first.complete(1);
        assertEquals(2 * links.size(), waiting.toCompletableFuture().get(3, TimeUnit.SECONDS).intValue());
    }
}
