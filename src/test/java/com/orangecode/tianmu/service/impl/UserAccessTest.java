package com.orangecode.tianmu.service.impl;

import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.extension.conditions.update.LambdaUpdateChainWrapper;
import com.orangecode.tianmu.application.CurrentUser;
import com.orangecode.tianmu.application.SessionAuthentication;
import com.orangecode.tianmu.common.ErrorCode;
import com.orangecode.tianmu.config.JsonConfig;
import com.orangecode.tianmu.controller.UserController;
import com.orangecode.tianmu.exception.BusinessException;
import com.orangecode.tianmu.mapper.UserMapper;
import com.orangecode.tianmu.model.dto.user.FollowRequest;
import com.orangecode.tianmu.model.dto.user.UserInfoRequest;
import com.orangecode.tianmu.model.entity.Follow;
import com.orangecode.tianmu.model.entity.User;
import com.orangecode.tianmu.model.entity.UserStats;
import com.orangecode.tianmu.service.UserStatsService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;
import org.springframework.mock.web.MockHttpServletRequest;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.util.ReflectionTestUtils.setField;

class UserAccessTest {
    private final MockHttpServletRequest request = new MockHttpServletRequest();
    private final UserServiceImpl users = spy(new UserServiceImpl());
    private final FollowServiceImpl follows = spy(new FollowServiceImpl());
    private final UserMapper reads = mock(UserMapper.class);
    private final UserStatsService stats = mock(UserStatsService.class);
    private final SessionAuthentication sessions = mock(SessionAuthentication.class);

    @BeforeEach void setup() {
        request.setAttribute(CurrentUser.ATTRIBUTE, 1L);
        for (var service : new Object[]{users, follows}) {
            setField(service, "currentUser", new CurrentUser(request));
            setField(service, "userStatsService", stats);
        }
        setField(users, "sessionAuthentication", sessions);
        setField(users, "followService", follows);
        setField(follows, "userReads", reads);
    }

    @Test void publicResponsesOnlyIncludeDisplayFields() throws Exception {
        var user = new User();
        user.setUserId(2L); user.setNickname("creator"); user.setPhone("private");
        user.setEmail("private@example.org"); user.setPassword("private"); user.setRole("admin");
        var balance = new UserStats();
        balance.setUserId(2L); balance.setCoinCount(50); balance.setFollowers(3);
        doReturn(List.of(user)).when(users).list();
        doReturn(user).when(users).getById(2L);
        when(stats.getById(2L)).thenReturn(balance);
        doReturn(1).when(follows).getFollowType(1L, 2L);
        var controller = new UserController();
        setField(controller, "userService", users);
        var json = new JsonConfig().jacksonObjectMapper(new Jackson2ObjectMapperBuilder());
        var expected = json.readTree("""
                {"userId":"2","nickname":"creator","avatar":null,"gender":null,"description":null,"createTime":null}
                """);
        assertEquals(expected, json.valueToTree(controller.listAllUsers()).get(0));
        assertEquals(expected, json.valueToTree(controller.getUserById(2L)));
        var input = new UserInfoRequest();
        input.setCreatorId(2L); input.setUserId(1L);
        assertEquals(json.readTree("""
                {"userId":"2","nickname":"creator","avatar":null,"gender":null,"description":null,
                 "followers":3,"following":null,"videoCount":null,"follow":1}
                """), json.valueToTree(controller.getUserInfo(input).getData()));
        for (String field : List.of("password", "email", "phone")) assertFalse(json.valueToTree(user).has(field));
    }

    @Test void mismatchedOrMissingIdentityCannotWrite() {
        var input = new FollowRequest();
        input.setUserId(2L); input.setCreatorId(3L);
        for (var error : List.of(ErrorCode.NO_AUTH_ERROR, ErrorCode.NOT_LOGIN_ERROR)) {
            assertEquals(error.getCode(), assertThrows(BusinessException.class, () -> follows.follow(input)).getCode());
            assertEquals(error.getCode(), assertThrows(BusinessException.class, () -> follows.chanelFollow(input)).getCode());
            assertEquals(error.getCode(), assertThrows(BusinessException.class, () -> users.userLogout(2L, request)).getCode());
            request.removeAttribute(CurrentUser.ATTRIBUTE);
        }
        verifyNoInteractions(reads, stats, sessions);
    }

    @Test void followAndUnfollowUseSessionOwnerWithOrWithoutLegacyField() {
        var input = new FollowRequest();
        input.setCreatorId(3L);
        when(reads.selectList(any(Wrapper.class))).thenReturn(List.of(new User(), new User()));
        var update = mock(LambdaUpdateChainWrapper.class, RETURNS_SELF);
        doReturn(update).when(stats).lambdaUpdate();
        doReturn(update).when(update).setSql(anyString(), any(Object[].class));
        doReturn(update).when(update).eq(any(), any());
        doReturn(update).when(update).gt(any(), any());
        when(update.update()).thenReturn(true);
        doReturn(true).when(follows).save(any(Follow.class));
        doReturn(true).when(follows).remove(any(Wrapper.class));
        assertTrue(follows.follow(input));
        verify(follows).save(argThat(row -> row.getUserId() == 1L && row.getCreatorId() == 3L));
        input.setUserId(1L);
        assertTrue(follows.chanelFollow(input));
        verify(follows).remove(any(Wrapper.class));
    }

    @Test void logoutRequiresTheAuthenticatedSessionToStillBeCurrent() {
        request.addHeader("Authorization", "Bearer original");
        when(sessions.logout(1L, "Bearer original")).thenReturn(true, false);
        assertTrue(users.userLogout(1L, request));
        assertEquals(ErrorCode.NOT_LOGIN_ERROR.getCode(),
                assertThrows(BusinessException.class, () -> users.userLogout(1L, request)).getCode());
    }
}
