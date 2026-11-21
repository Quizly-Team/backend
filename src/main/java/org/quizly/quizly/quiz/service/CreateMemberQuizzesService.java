package org.quizly.quizly.quiz.service;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.stream.Collectors;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.RequiredArgsConstructor;
import lombok.Setter;
import lombok.ToString;
import lombok.experimental.SuperBuilder;
import lombok.extern.log4j.Log4j2;
import org.quizly.quizly.account.service.ReadUserService;
import org.quizly.quizly.account.service.ReadUserService.ReadUserRequest;
import org.quizly.quizly.account.service.ReadUserService.ReadUserResponse;
import org.quizly.quizly.core.application.BaseRequest;
import org.quizly.quizly.core.application.BaseResponse;
import org.quizly.quizly.core.application.BaseService;
import org.quizly.quizly.core.domain.entity.Quiz;
import org.quizly.quizly.core.domain.entity.SolveHistory;
import org.quizly.quizly.core.domain.entity.User;
import org.quizly.quizly.core.domain.repository.QuizRepository;
import org.quizly.quizly.core.domain.repository.SolveHistoryRepository;
import org.quizly.quizly.core.exception.DomainException;
import org.quizly.quizly.core.exception.error.BaseErrorCode;
import org.quizly.quizly.core.util.AsyncTaskUtil;
import org.quizly.quizly.core.util.TaskSlotLimiter;
import org.quizly.quizly.core.util.TextProcessingUtil;
import org.quizly.quizly.oauth.UserPrincipal;
import org.quizly.quizly.quiz.dto.response.GeneratedQuizResponse;
import org.quizly.quizly.quiz.service.CreateMemberQuizzesService.CreateMemberQuizzesRequest;
import org.quizly.quizly.quiz.service.CreateMemberQuizzesService.CreateMemberQuizzesResponse;
import org.quizly.quizly.quiz.service.CreateQuizService.CreateQuizRequest;
import org.quizly.quizly.quiz.service.CreateQuizService.CreateQuizResponse;
import org.quizly.quizly.quiz.service.CreateTopicService.CreateTopicRequest;
import org.quizly.quizly.quiz.service.CreateTopicService.CreateTopicResponse;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

@Log4j2
@Service
@RequiredArgsConstructor
public class CreateMemberQuizzesService implements
    BaseService<CreateMemberQuizzesRequest, CreateMemberQuizzesResponse> {

    private final CreateQuizService createQuizService;
    private final CreateTopicService createTopicService;
    private final QuizRepository quizRepository;
    private final ReadUserService readUserService;
    private final SolveHistoryRepository solveHistoryRepository;
    private final TaskSlotLimiter quizSlotLimiter;
    private final Executor openAiTaskExecutor;

    private static final int DEFAULT_QUIZ_COUNT = 10;
    private static final int CREATE_QUIZ_COUNT = 12;
    private static final int DEFAULT_QUIZ_BATCH_SIZE = 2;
    private static final int DEFAULT_CHUNK_SIZE = 550;
    private static final int DEFAULT_CHUNK_OVERLAP = 100;

    @Override
    public CreateMemberQuizzesResponse execute(CreateMemberQuizzesRequest request) {
        if (request == null || !request.isValid()) {
            return CreateMemberQuizzesResponse.builder()
                .success(false)
                .errorCode(CreateMemberQuizzesErrorCode.NOT_EXIST_REQUIRED_PARAMETER)
                .build();
        }

        ReadUserResponse readUserResponse = readUserService.execute(
            ReadUserRequest.builder()
                .userPrincipal(request.getUserPrincipal())
                .build()
        );

        if (!readUserResponse.isSuccess()) {
            return CreateMemberQuizzesResponse.builder()
                .success(false)
                .errorCode(CreateMemberQuizzesErrorCode.NOT_FOUND_USER)
                .build();
        }
        User user = readUserResponse.getUser();

        List<String> chunkList = TextProcessingUtil.createChunkList(
            request.getPlainText(), DEFAULT_CHUNK_SIZE, DEFAULT_CHUNK_OVERLAP);
        if (chunkList.isEmpty()) {
            log.warn("[CreateMemberQuizzesService] Failed to create chunks from plainText");
            return CreateMemberQuizzesResponse.builder()
                .success(false)
                .errorCode(CreateMemberQuizzesErrorCode.FAILED_CREATE_CHUNK)
                .build();
        }

        Quiz.QuizType type = request.getType();
        int taskCount = (CREATE_QUIZ_COUNT + DEFAULT_QUIZ_BATCH_SIZE - 1) / DEFAULT_QUIZ_BATCH_SIZE;
        int acquired = quizSlotLimiter.tryAcquire(taskCount + 1);
        if (acquired == 0) {
            return CreateMemberQuizzesResponse.builder()
                .success(false)
                .errorCode(CreateMemberQuizzesErrorCode.QUIZ_GENERATION_BUSY)
                .build();
        }

        TaskSlotLimiter.SlotLease lease = quizSlotLimiter.lease(acquired);

        CreateTopicResponse createTopicResponse;
        List<GeneratedQuizResponse> generatedQuizResponseList;
        try {
            CompletableFuture<CreateTopicResponse> topicFuture = lease.track(CompletableFuture
                .supplyAsync(() -> createTopicService.execute(
                    CreateTopicRequest.builder()
                        .plainText(request.getPlainText())
                        .build()), openAiTaskExecutor)
                .exceptionally(ex -> {
                    log.error("[CreateMemberQuizzesService] Topic task failed", ex);
                    return null;
                }));

            List<CompletableFuture<CreateQuizResponse>> futures = AsyncTaskUtil.requestAsyncTasks(
                chunkList,
                CREATE_QUIZ_COUNT,
                DEFAULT_QUIZ_BATCH_SIZE,
                (chunk, batchSize) -> createQuizService.execute(
                    CreateQuizRequest.builder()
                        .type(type)
                        .quizCount(batchSize)
                        .plainText(chunk)
                        .build()
                ),
                "CreateMemberQuizzesService"
            ).stream().map(lease::track).toList();
            CompletableFuture.allOf(futures.toArray(new CompletableFuture[0])).join();
            createTopicResponse = topicFuture.join();
            generatedQuizResponseList = AsyncTaskUtil.joinAsyncTasks(
                futures, response -> {
                    if (response.isSuccess()) {
                        return response.getGeneratedQuizResponseList();
                    }
                    return null;
                });
        } finally {
            lease.releaseAll();
        }

        if (createTopicResponse == null || !createTopicResponse.isSuccess()) {
            log.warn("[CreateMemberQuizzesService] Failed to create topic. Response: {}",
                createTopicResponse);
            return CreateMemberQuizzesResponse.builder()
                .success(false)
                .errorCode(CreateMemberQuizzesErrorCode.FAILED_CREATE_TOPIC)
                .build();
        }

        if (generatedQuizResponseList.isEmpty()
            || generatedQuizResponseList.size() < DEFAULT_QUIZ_COUNT) {
            log.info("[CreateMemberQuizzesService] No quizzes were generated from OpenAi.");
            return CreateMemberQuizzesResponse.builder()
                .success(false)
                .errorCode(CreateMemberQuizzesErrorCode.OPENAI_QUIZ_GENERATION_FAILED)
                .build();
        }

        List<GeneratedQuizResponse> mutableList = new ArrayList<>(generatedQuizResponseList);
        Collections.shuffle(mutableList);

        List<Quiz> quizList = saveQuiz(
            mutableList.stream()
                .limit(DEFAULT_QUIZ_COUNT)
                .collect(Collectors.toList()),
            user,
            createTopicResponse.getTopic()
        );

        return CreateMemberQuizzesResponse.builder()
            .quizList(quizList)
            .build();
    }

    private List<Quiz> saveQuiz(List<GeneratedQuizResponse> generatedQuizResponseList, User user,
        String topic) {
        List<Quiz> quizList = generatedQuizResponseList.stream()
            .map(generatedQuizResponse -> Quiz.builder()
                .quizText(generatedQuizResponse.getQuiz())
                .answer(generatedQuizResponse.getAnswer())
                .quizType(generatedQuizResponse.getType())
                .explanation(generatedQuizResponse.getExplanation())
                .options(generatedQuizResponse.getOptions())
                .topic(topic)
                .user(user)
                .guest(false)
                .build())
            .collect(Collectors.toList());

        List<Quiz> savedQuizList = quizRepository.saveAll(quizList);

        List<SolveHistory> initialHistoryList = savedQuizList.stream()
            .map(quiz -> SolveHistory.builder()
                .user(user)
                .quiz(quiz)
                .isCorrect(false)
                .submittedAt(LocalDateTime.now())
                .build())
            .collect(Collectors.toList());

        solveHistoryRepository.saveAll(initialHistoryList);

        return savedQuizList;
    }

    @Getter
    @RequiredArgsConstructor
    public enum CreateMemberQuizzesErrorCode implements BaseErrorCode<DomainException> {

        NOT_EXIST_REQUIRED_PARAMETER(HttpStatus.BAD_REQUEST, "요청 파라미터가 존재하지 않습니다."),
        NOT_FOUND_USER(HttpStatus.NOT_FOUND, "유저를 찾을 수 없습니다."),
        FAILED_CREATE_TOPIC(HttpStatus.INTERNAL_SERVER_ERROR, "주제 생성에 실패하였습니다."),
        FAILED_CREATE_CHUNK(HttpStatus.INTERNAL_SERVER_ERROR, "텍스트 청크 생성에 실패하였습니다."),
        FAILED_CREATE_OPENAI_REQUEST(HttpStatus.INTERNAL_SERVER_ERROR, "OPENAI 서버 요청 생성에 실패하였습니다."),
        OPENAI_QUIZ_GENERATION_FAILED(HttpStatus.INTERNAL_SERVER_ERROR,
            "OPENAI 서버에서 퀴즈 생성에 실패하였습니다."),
        QUIZ_GENERATION_BUSY(HttpStatus.SERVICE_UNAVAILABLE,
            "현재 문제 생성 요청이 많습니다. 잠시 후 다시 시도해주세요.");

        private final HttpStatus httpStatus;

        private final String message;

        @Override
        public DomainException toException() {
            return new DomainException(httpStatus, this);
        }
    }


    @Getter
    @Setter
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @ToString
    public static class CreateMemberQuizzesRequest implements BaseRequest {

        private String plainText;

        private Quiz.QuizType type;

        private UserPrincipal userPrincipal;

        @Override
        public boolean isValid() {
            return plainText != null && !plainText.isEmpty() && type != null
                && userPrincipal != null;
        }
    }

    @Getter
    @Setter
    @SuperBuilder
    @NoArgsConstructor
    @AllArgsConstructor
    @ToString
    public static class CreateMemberQuizzesResponse extends
        BaseResponse<CreateMemberQuizzesErrorCode> {

        private List<Quiz> quizList;
    }
}