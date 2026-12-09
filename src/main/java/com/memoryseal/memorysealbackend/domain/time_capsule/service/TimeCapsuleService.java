package com.memoryseal.memorysealbackend.domain.time_capsule.service;

import com.memoryseal.memorysealbackend.domain.contributor.entity.Contributor;
import com.memoryseal.memorysealbackend.domain.contributor.entity.ContributorRole;
import com.memoryseal.memorysealbackend.domain.contributor.repository.ContributorJpaRepository;
import com.memoryseal.memorysealbackend.domain.seasonal_push.entity.Season;
import com.memoryseal.memorysealbackend.domain.seasonal_push.entity.SeasonalPush;
import com.memoryseal.memorysealbackend.domain.seasonal_push.repository.SeasonalPushJpaRepository;
import com.memoryseal.memorysealbackend.domain.time_capsule.controller.dto.req.TimeCapsuleCreateDto;
import com.memoryseal.memorysealbackend.domain.time_capsule.controller.dto.req.TimeCapsuleUpdateDto;
import com.memoryseal.memorysealbackend.domain.time_capsule.controller.dto.res.*;
import com.memoryseal.memorysealbackend.domain.time_capsule.entity.TimeCapsule;
import com.memoryseal.memorysealbackend.domain.time_capsule.entity.TimeCapsuleContent;
import com.memoryseal.memorysealbackend.domain.time_capsule.entity.TimeCapsuleStatus;
import com.memoryseal.memorysealbackend.domain.time_capsule.repository.ContentJpaRepository;
import com.memoryseal.memorysealbackend.domain.time_capsule.repository.TimeCapsuleJpaRepository;
import com.memoryseal.memorysealbackend.domain.time_capsule.repository.WateringJpaRepository;
import com.memoryseal.memorysealbackend.domain.user.entity.User;
import com.memoryseal.memorysealbackend.global.aws.service.S3Service;
import com.memoryseal.memorysealbackend.global.error.ErrorCode;
import com.memoryseal.memorysealbackend.global.error.Exception.AuthException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class TimeCapsuleService {
    private final TimeCapsuleJpaRepository timeCapsuleJpaRepository;
    private final ContributorJpaRepository contributorJpaRepository;
    private final ContentJpaRepository contentJpaRepository;
    private final WateringJpaRepository wateringJpaRepository;
    private final SeasonalPushJpaRepository seasonalPushJpaRepository;
    private final S3Service s3Service;

    private Long getCurrentUserId() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if(authentication == null || !authentication.isAuthenticated()) {
            throw new AuthException(ErrorCode.NEED_LOGIN);
        }
        Object principal = authentication.getPrincipal();
        Long currentUserId;
        if(principal instanceof User) {
            currentUserId = ((User) principal).getId();
        }else if(principal instanceof String) {
            currentUserId = Long.valueOf((String) principal);
        }else {
            log.error("예상치 못한 Principal 타입: {}", principal.getClass().getName());
            throw new AuthException(ErrorCode.NEED_LOGIN);
        }
        return currentUserId;
    }

    public TimeCapsuleCreateResDto createTimeCapsule(TimeCapsuleCreateDto timeCapsuleCreateDto, MultipartFile mainImage) throws IOException {
        Long currentUserId = getCurrentUserId();

        log.info("타임캡슐 생성 시작 - 유저 ID: {}", currentUserId);

        try{
            LocalDate today = LocalDate.now(ZoneId.of("Asia/Seoul"));
            TimeCapsule timeCapsule = TimeCapsule.builder()
                    .title(timeCapsuleCreateDto.getTitle())
                    .description(timeCapsuleCreateDto.getDescription())
                    .timeCapsuleStatus(TimeCapsuleStatus.BEFOREBURIED)
                    .createdAt(today)
                    .updatedAt(today)
                    .timeCapsuleActiveStatus(true)
                    .userId(currentUserId)
                    .build();

            TimeCapsule savedTimeCapsule = timeCapsuleJpaRepository.save(timeCapsule);
            log.info("타임캡슐 DB 저장 완료 - 생성된 ID: {}", savedTimeCapsule.getId());

            if(mainImage != null && !mainImage.isEmpty()) {
                log.info("이미지 업로드 시도: {}", mainImage.getOriginalFilename());
                s3Service.uploadImage(mainImage, savedTimeCapsule.getId());
            }

            Contributor hostContributor = Contributor.builder()
                    .contributorRole(ContributorRole.HOST)
                    .userId(currentUserId)
                    .timeCapsuleId(savedTimeCapsule.getId())
                    .build();
            contributorJpaRepository.save(hostContributor);
            log.info("Contributor 저장 완료");

            timeCapsuleJpaRepository.save(timeCapsule);

            return TimeCapsuleCreateResDto.toDto(timeCapsule);
        } catch (Exception e) {
            log.error("타임캡슐 생성 중 오류 발생: {}", e.getMessage());
            throw e;
        }
    }

    @Transactional
    public TimeCapsuleResponseDto getDetail(Long id) {
        Long currentUserId = getCurrentUserId();
        Contributor contributor = contributorJpaRepository.findByUserIdAndTimeCapsuleId(currentUserId, id)
                .orElseThrow(() -> new AuthException(ErrorCode.ACCESS_DENIED));
        TimeCapsule timeCapsule = timeCapsuleJpaRepository.findById(id).orElseThrow(
                () -> new AuthException(ErrorCode.TIMECAPSULE_NOT_FOUND)
        );

        boolean animationShown = contributor.isAnimationShown();
        if(timeCapsule.getTimeCapsuleStatus() == TimeCapsuleStatus.OPENED && !animationShown) {
            contributor.markAnimationShown();
        }

        confirmIfMatches(currentUserId, id);

        List<TimeCapsuleContent> myContents = contentJpaRepository.findByTimeCapsuleIdAndUserId(id, currentUserId);

        int myContentCount = (int) myContents.stream()
                .filter(c -> c.getContent() != null && !c.getContent().isBlank())
                .count();

        int myImageCount = (int) myContents.stream()
                .mapToLong(c -> c.getAttachedFiles().size())
                .sum();

        return TimeCapsuleResponseDto.builder()
                .title(timeCapsule.getTitle())
                .description(timeCapsule.getDescription())
                .createdAt(timeCapsule.getCreatedAt())
                .buriedAt(timeCapsule.getBuriedAt())
                .openedAt(timeCapsule.getOpenedAt())
                .mainImageUrl(timeCapsule.getMainImage().getFileUrl())
                .timeCapsuleStatus(timeCapsule.getTimeCapsuleStatus())
                .userRole(contributor.getContributorRole())
                .myContentCount(myContentCount)
                .myImageCount(myImageCount)
                .animationShown(animationShown)
                .build();
    }

    @Transactional
    public void confirmIfMatches(Long userId, Long capsuleId) {
        LocalDate today = LocalDate.now(ZoneId.of("Asia/Seoul"));
        Season currentSeason = Season.from(today.getMonthValue());
        int currentYear = today.getYear();

        seasonalPushJpaRepository.findByUserIdAndSeasonAndYear(userId, currentSeason, currentYear)
                .filter(h -> h.getConfirmedAt() == null)
                .filter(h -> h.getTimeCapsuleId().equals(capsuleId))
                .ifPresent(SeasonalPush::confirm);
    }

    public List<UnOpenedTimeCapsuleDto> getUnOpenedTimeCapsule() {
        Long currentUserId = getCurrentUserId();
        List<Contributor> contributors = contributorJpaRepository.findByUserIdAndAnimationShownFalse(currentUserId);

        if(contributors.isEmpty()) {
            return Collections.emptyList();
        }

        List<Long> candidateIds = contributors.stream()
                .map(Contributor::getTimeCapsuleId)
                .toList();

        List<TimeCapsule> openedTimeCapsules = timeCapsuleJpaRepository.findByIdInAndTimeCapsuleStatus(candidateIds, TimeCapsuleStatus.OPENED);

        if(openedTimeCapsules.isEmpty()) {
            return Collections.emptyList();
        }

        List<Long> timeCapsuleIds = openedTimeCapsules.stream()
                .map(TimeCapsule::getId)
                .toList();

        Map<Long, Long> wateringCountMap = wateringJpaRepository.countByTimeCapsuleIdIn(timeCapsuleIds).stream()
                .collect(Collectors.toMap(
                        row -> (Long) row[0],
                        row -> (Long) row[1]
                ));

        return openedTimeCapsules.stream()
                .map(timeCapsule -> {
                    int stage = 1;
                    if(timeCapsule.getBuriedAt() != null && timeCapsule.getOpenedAt() != null) {
                        long totalDays = ChronoUnit.DAYS.between(
                                timeCapsule.getBuriedAt(),
                                timeCapsule.getOpenedAt()
                        );
                        long wateringCount = wateringCountMap.getOrDefault(timeCapsule.getId(), 0L);
                        if(wateringCount > 0) {
                            double percentage = totalDays == 0 ? 0 : (double) wateringCount / totalDays * 100;
                            stage = Math.min((int) Math.ceil(percentage / 25) + 1, 5);
                        }
                    }
                    return UnOpenedTimeCapsuleDto.builder()
                            .timeCapsuleId(timeCapsule.getId())
                            .title(timeCapsule.getTitle())
                            .openedAt(timeCapsule.getOpenedAt())
                            .mainImageUrl(timeCapsule.getMainImage().getFileUrl())
                            .stage(stage)
                            .build();
                })
                .toList();
    }

    public Page<TimeCapsuleNameDto> getMyTimeCapsule(TimeCapsuleStatus status, Pageable pageable) {
        Long currentUserId = getCurrentUserId();

        List<Contributor> contributors = contributorJpaRepository.findByUserId(currentUserId);

        if(contributors.isEmpty()) {
            return Page.empty(pageable);
        }

        List<Long> timeCapsuleIds = contributors.stream()
                .map(Contributor::getTimeCapsuleId)
                .toList();

        List<TimeCapsule> timeCapsules = (status != null)
                ? timeCapsuleJpaRepository.findByIdInAndTimeCapsuleStatus(timeCapsuleIds, status)
                : timeCapsuleJpaRepository.findAllById(timeCapsuleIds);

        if(timeCapsules.isEmpty()) {
            return Page.empty(pageable);
        }

        Map<Long, TimeCapsule> timeCapsuleMap = timeCapsules.stream()
                .collect(Collectors.toMap(TimeCapsule::getId, t -> t));

        List<Long> filteredTimeCapsuleIds = timeCapsules.stream()
                .map(TimeCapsule::getId)
                .toList();

        Map<Long, Long> wateringCountMap = wateringJpaRepository.countByTimeCapsuleIdIn(filteredTimeCapsuleIds).stream()
                .collect(Collectors.toMap(
                        row -> (Long) row[0],
                        row -> (Long) row[1]
                ));

        List<TimeCapsuleNameDto> filteredAndSortedList = contributors.stream()
                .filter(c -> timeCapsuleMap.containsKey(c.getTimeCapsuleId()))
                .map(contributor -> {
                    TimeCapsule timeCapsule = timeCapsuleMap.get(contributor.getTimeCapsuleId());
                    if(timeCapsule == null) {
                        throw new AuthException(ErrorCode.TIMECAPSULE_NOT_FOUND);
                    }

                    int stage = 1;
                    if(timeCapsule.getBuriedAt() != null && timeCapsule.getOpenedAt() != null) {
                        long totalDays = ChronoUnit.DAYS.between(
                                timeCapsule.getBuriedAt(),
                                timeCapsule.getOpenedAt()
                        );
                        long wateringCount = wateringCountMap.getOrDefault(timeCapsule.getId(), 0L);
                        if(wateringCount > 0) {
                            double percentage = totalDays == 0 ? 0 : (double) wateringCount / totalDays * 100;
                            stage = Math.min((int) Math.ceil(percentage / 25) + 1, 5);
                        }
                    }

                    return TimeCapsuleNameDto.builder()
                            .timeCapsuleId(timeCapsule.getId())
                            .title(timeCapsule.getTitle())
                            .openedAt(timeCapsule.getOpenedAt())
                            .createdAt(timeCapsule.getCreatedAt())
                            .mainImageUrl(timeCapsule.getMainImage().getFileUrl())
                            .timeCapsuleStatus(timeCapsule.getTimeCapsuleStatus())
                            .role(contributor.getContributorRole())
                            .stage(stage)
                            .build();
                })
                .sorted(Comparator.comparing(TimeCapsuleNameDto::getCreatedAt).reversed())
                .toList();

        long offset = pageable.getOffset();
        if(offset >= filteredAndSortedList.size()) {
            return new PageImpl<>(List.of(), pageable, filteredAndSortedList.size());
        }
        int start = Math.toIntExact(offset);
        int end = (int) Math.min(offset + (long) pageable.getPageSize(), filteredAndSortedList.size());

        List<TimeCapsuleNameDto> pageContent = filteredAndSortedList.subList(start, end);

        return new PageImpl<>(pageContent, pageable, filteredAndSortedList.size());
    }

    @Transactional
    public TimeCapsuleUpdateResDto updateTimeCapsule(Long capsuleId, TimeCapsuleUpdateDto timeCapsuleUpdateDto, MultipartFile mainImage) throws IOException {
        Long currentUserId = getCurrentUserId();
        TimeCapsule timeCapsule = timeCapsuleJpaRepository.findById(capsuleId).orElseThrow(
                () -> new AuthException(ErrorCode.TIMECAPSULE_NOT_FOUND)
        );
        if(timeCapsule.getTimeCapsuleStatus() != TimeCapsuleStatus.BEFOREBURIED) {
            throw new AuthException(ErrorCode.ALREADY_BURIED);
        }
        if(!timeCapsule.getUserId().equals(currentUserId)) {
            throw new AuthException(ErrorCode.ACCESS_DENIED);
        }

        if(timeCapsuleUpdateDto != null) {
            if(timeCapsuleUpdateDto.getTitle() != null) {
                timeCapsule.setTitle(timeCapsuleUpdateDto.getTitle());
            }
            if(timeCapsuleUpdateDto.getDescription() != null) {
                timeCapsule.setDescription(timeCapsuleUpdateDto.getDescription());
            }
        }

        timeCapsule.setUpdatedAt(LocalDate.now(ZoneId.of("Asia/Seoul")));

        if(mainImage != null && !mainImage.isEmpty()) {
            log.info("이미지 업로드 시도: {}", mainImage.getOriginalFilename());
            s3Service.uploadImage(mainImage, capsuleId);
        }

        timeCapsuleJpaRepository.save(timeCapsule);

        return TimeCapsuleUpdateResDto.toDto(timeCapsule);
    }

    @Transactional
    public void deleteCapsule(Long capsuleId) {
        Long currentUserId = getCurrentUserId();

        TimeCapsule timeCapsule = timeCapsuleJpaRepository.findById(capsuleId)
                .orElseThrow(() -> new AuthException(ErrorCode.TIMECAPSULE_NOT_FOUND));

        Contributor contributor = contributorJpaRepository.findByUserIdAndTimeCapsuleId(currentUserId, capsuleId)
                .orElseThrow(() -> new AuthException(ErrorCode.ACCESS_DENIED));
        if(contributor.getContributorRole() != ContributorRole.HOST) {
            throw new AuthException(ErrorCode.ACCESS_DENIED);
        }

        if(timeCapsule.getMainImage() != null) {
            s3Service.deleteFileFromS3(timeCapsule.getMainImage().getFileUrl());
        }
        timeCapsule.getContents().forEach(content -> {
            content.getAttachedFiles().forEach(file -> {
                s3Service.deleteFileFromS3(file.getFileUrl());
            });
        });

        contributorJpaRepository.deleteByTimeCapsuleId(capsuleId);

        timeCapsuleJpaRepository.delete(timeCapsule);
    }

    public TimeCapsuleStatus getTimeCapsuleStatus(Long capsuleId) {
        Long currentUserId = getCurrentUserId();

        boolean isContributor = contributorJpaRepository.existsByTimeCapsuleIdAndUserId(capsuleId, currentUserId);

        if(!isContributor) {
            throw new AuthException(ErrorCode.ACCESS_DENIED);
        }

        TimeCapsule timeCapsule = timeCapsuleJpaRepository.findById(capsuleId)
                .orElseThrow(() -> new AuthException(ErrorCode.TIMECAPSULE_NOT_FOUND));

        return timeCapsule.getTimeCapsuleStatus();
    }

}
