package com.orangecode.tianmu.service.impl;

import com.orangecode.tianmu.application.CurrentUser;
import com.orangecode.tianmu.application.UploadSessions;
import com.orangecode.tianmu.model.dto.video.VideoSubmitRequest;
import com.orangecode.tianmu.model.entity.Video;
import com.orangecode.tianmu.model.entity.VideoStats;
import com.orangecode.tianmu.service.CategoryService;
import com.orangecode.tianmu.service.FileService;
import com.orangecode.tianmu.service.UserService;
import com.orangecode.tianmu.service.UserStatsService;
import com.orangecode.tianmu.service.VideoStatsService;
import com.orangecode.tianmu.utils.BitMapBloomUtil;
import com.orangecode.tianmu.utils.MinioUtil;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

class VideoServiceImplTest {

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void submitSuppliesExplicitTimestampsInsteadOfDatabaseUtcDefault() throws Exception {
        var service = spy(new VideoServiceImpl());
        var currentUser = mock(CurrentUser.class);
        var uploads = mock(UploadSessions.class);
        var minioUtil = mock(MinioUtil.class);
        var fileService = mock(FileService.class);
        var userService = mock(UserService.class);
        var categoryService = mock(CategoryService.class);
        var videoStatsService = mock(VideoStatsService.class);
        var userStatsService = mock(UserStatsService.class);

        var fileQuery = mock(com.baomidou.mybatisplus.extension.conditions.query.LambdaQueryChainWrapper.class, RETURNS_SELF);
        var userQuery = mock(com.baomidou.mybatisplus.extension.conditions.query.LambdaQueryChainWrapper.class, RETURNS_SELF);
        var catQuery = mock(com.baomidou.mybatisplus.extension.conditions.query.LambdaQueryChainWrapper.class, RETURNS_SELF);
        var statsUpdate = mock(com.baomidou.mybatisplus.extension.conditions.update.LambdaUpdateChainWrapper.class, RETURNS_SELF);

        when(currentUser.requireMatchingUser(1L)).thenReturn(1L);
        when(minioUtil.updateCover(any())).thenReturn("/cover/test.jpg");
        when(fileService.lambdaQuery()).thenReturn(fileQuery);
        doReturn(fileQuery).when(fileQuery).eq(any(), any());
        when(fileQuery.exists()).thenReturn(true);
        when(userService.lambdaQuery()).thenReturn(userQuery);
        doReturn(userQuery).when(userQuery).eq(any(), any());
        when(userQuery.exists()).thenReturn(true);
        when(categoryService.lambdaQuery()).thenReturn(catQuery);
        doReturn(catQuery).when(catQuery).eq(any(), any());
        when(catQuery.exists()).thenReturn(true);
        when(videoStatsService.save(any(VideoStats.class))).thenReturn(true);
        when(userStatsService.lambdaUpdate()).thenReturn(statsUpdate);
        doReturn(statsUpdate).when(statsUpdate).setSql(anyString(), any(Object[].class));
        doReturn(statsUpdate).when(statsUpdate).eq(any(), any());
        when(statsUpdate.update()).thenReturn(true);

        ReflectionTestUtils.setField(service, "currentUser", currentUser);
        ReflectionTestUtils.setField(service, "uploads", uploads);
        ReflectionTestUtils.setField(service, "json", new com.fasterxml.jackson.databind.ObjectMapper());
        ReflectionTestUtils.setField(service, "videoMapper", mock(com.orangecode.tianmu.mapper.VideoMapper.class));
        ReflectionTestUtils.setField(service, "minioUtil", minioUtil);
        ReflectionTestUtils.setField(service, "fileService", fileService);
        ReflectionTestUtils.setField(service, "userService", userService);
        ReflectionTestUtils.setField(service, "categoryService", categoryService);
        ReflectionTestUtils.setField(service, "videoStatsService", videoStatsService);
        ReflectionTestUtils.setField(service, "userStatsService", userStatsService);

        var saved = new AtomicReference<Video>();
        doAnswer(call -> {
            saved.set(call.getArgument(0));
            return true;
        }).when(service).save(any(Video.class));

        var req = new VideoSubmitRequest();
        req.setUserId(1L);
        req.setTitle("显式时间戳测试稿件");
        req.setDescription("验证 createTime/updateTime");
        req.setType(1);
        req.setDuration(12.5);
        req.setCategoryId(1);
        req.setTags("[\"测试\"]");
        req.setFileUrl("/video/test.mp4");
        req.setFile(new MockMultipartFile("file", "cover.jpg", "image/jpeg", new byte[]{1, 2, 3}));

        long before;
        long after;
        try (var bloom = mockStatic(BitMapBloomUtil.class)) {
            before = System.currentTimeMillis();
            assertTrue(service.submit(req));
            after = System.currentTimeMillis();
            bloom.verify(() -> BitMapBloomUtil.add(anyString()));
        }

        assertNotNull(saved.get());
        assertNotNull(saved.get().getCreateTime());
        assertNotNull(saved.get().getUpdateTime());
        assertTrue(saved.get().getCreateTime().getTime() >= before && saved.get().getCreateTime().getTime() <= after);
        assertEquals(saved.get().getCreateTime(), saved.get().getUpdateTime());
    }
}
