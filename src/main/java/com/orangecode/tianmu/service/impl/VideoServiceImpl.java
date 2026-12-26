package com.orangecode.tianmu.service.impl;

import java.util.*;
import java.util.concurrent.TimeUnit;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.orangecode.tianmu.common.ErrorCode;
import com.orangecode.tianmu.application.CurrentUser;
import com.orangecode.tianmu.application.VideoLookup;
import com.orangecode.tianmu.constants.SnowflakeConstant;
import com.orangecode.tianmu.constants.VideoConstant;
import com.orangecode.tianmu.exception.BusinessException;
import com.orangecode.tianmu.exception.ThrowUtils;
import com.orangecode.tianmu.mapper.VideoMapper;
import com.orangecode.tianmu.model.dto.video.VideoActionRequest;
import com.orangecode.tianmu.model.dto.video.VideoSubmitRequest;
import com.orangecode.tianmu.model.entity.*;
import com.orangecode.tianmu.model.vo.bullet.OnlineBulletResponse;
import com.orangecode.tianmu.model.vo.video.*;
import com.orangecode.tianmu.service.*;
import com.orangecode.tianmu.utils.BitMapBloomUtil;
import com.orangecode.tianmu.utils.MinioUtil;

import cn.hutool.core.lang.Snowflake;
import cn.hutool.core.util.IdUtil;
import cn.hutool.crypto.digest.DigestUtil;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.Resource;
import org.springframework.context.annotation.Lazy;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;


@Service
public class VideoServiceImpl extends ServiceImpl<VideoMapper, Video>
    implements VideoService {



    @Resource
    private MinioUtil minioUtil;


    @Resource
    private FileService fileService;

    @Resource
    private UserService userService;

    @Resource
    private CurrentUser currentUser;

    @Resource
    private VideoLookup videoLookup;

    @Resource
    private com.orangecode.tianmu.application.UploadSessions uploads;

    @Resource
    private CategoryService categoryService;


    @Resource
    private VideoStatsService videoStatsService;

    @Resource
    private UserStatsService userStatsService;

    @Resource
    private VideoMapper videoMapper;

    @Resource
    private BulletService bulletService;


    @Resource
    private LikeService likeService;

    @Resource
    private  FavoriteService favoriteService;

    @Resource
    private CoinService coinService;

    @Resource
    private StringRedisTemplate stringRedisTemplate;


    @Resource
    private FollowService followService;

    @Resource
    private ObjectMapper json;

    private static boolean fits(String text, int limit) {
        return text != null && text.codePointCount(0, text.length()) <= limit;
    }

    private void validateTags(String tags) {
        ThrowUtils.throwIf(!fits(tags, 2048) || tags.isBlank(), ErrorCode.PARAMS_ERROR);
        try {
            var array = json.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(tags);
            ThrowUtils.throwIf(array == null || !array.isArray(), ErrorCode.PARAMS_ERROR);
            for (var tag : array) {
                ThrowUtils.throwIf(!tag.isTextual() || tag.textValue().isBlank(), ErrorCode.PARAMS_ERROR);
            }
        } catch (JsonProcessingException invalid) {
            throw new BusinessException(ErrorCode.PARAMS_ERROR, "标签必须是字符串数组");
        }
    }

    @Override
    @Transactional(rollbackFor = Exception.class, isolation = Isolation.READ_COMMITTED)
    public boolean submit(VideoSubmitRequest videoSubmitRequest) throws Exception {
        ThrowUtils.throwIf(videoSubmitRequest == null, ErrorCode.PARAMS_ERROR);
        Long userId = videoSubmitRequest.getUserId();
        long owner = currentUser.requireMatchingUser(userId);
        ThrowUtils.throwIf(userId == null, ErrorCode.PARAMS_ERROR);
        var cover = videoSubmitRequest.getFile();
        ThrowUtils.throwIf(cover == null || cover.isEmpty() || cover.getOriginalFilename() == null
                || cover.getOriginalFilename().isBlank(), ErrorCode.PARAMS_ERROR);
        ThrowUtils.throwIf(cover.getSize() > 1024 * 1024, ErrorCode.FILE_SIZE_ERROR);
        String fileUrl = videoSubmitRequest.getFileUrl();
        String title = videoSubmitRequest.getTitle();
        String description = videoSubmitRequest.getDescription();
        Integer type = videoSubmitRequest.getType();
        Double duration = videoSubmitRequest.getDuration();
        Integer categoryId = videoSubmitRequest.getCategoryId();
        String tags = videoSubmitRequest.getTags();
        ThrowUtils.throwIf(!fits(fileUrl, 2048) || fileUrl.isBlank(), ErrorCode.PARAMS_ERROR);
        ThrowUtils.throwIf(!fits(title, 255) || title.isBlank(), ErrorCode.PARAMS_ERROR);
        ThrowUtils.throwIf(!fits(description, 4096), ErrorCode.PARAMS_ERROR);
        ThrowUtils.throwIf(type == null || (type != 1 && type != 2), ErrorCode.PARAMS_ERROR);
        ThrowUtils.throwIf(duration == null || !Double.isFinite(duration) || duration <= 0, ErrorCode.PARAMS_ERROR);
        validateTags(tags);

        uploads.requireCompleted(owner, fileUrl);
        ThrowUtils.throwIf(!fileService.lambdaQuery().eq(File::getFileUrl, fileUrl).exists(), ErrorCode.PARAMS_ERROR);
        ThrowUtils.throwIf(!userService.lambdaQuery().eq(User::getUserId, userId).exists(), ErrorCode.PARAMS_ERROR);
        ThrowUtils.throwIf(categoryId == null || !categoryService.lambdaQuery().eq(Category::getCategoryId, categoryId).exists(), ErrorCode.PARAMS_ERROR);

        String hash = DigestUtil.sha256Hex(json.writeValueAsBytes(Arrays.asList(fileUrl, title, type, duration,
                categoryId, tags, description, DigestUtil.sha256Hex(cover.getBytes()))));
        // Older clients have no submission ID. Only collapse identical requests from the same owner.
        String key = videoSubmitRequest.getSubmissionId() == null ? hash : videoSubmitRequest.getSubmissionId().toString();
        long videoId = IdUtil.getSnowflake(SnowflakeConstant.WORKER_ID, SnowflakeConstant.DATA_CENTER_ID).nextId();
        try {
            videoMapper.claimSubmission(owner, key, hash, videoId);
        } catch (DuplicateKeyException duplicate) {
            ThrowUtils.throwIf(!hash.equals(videoMapper.submissionHash(owner, key)), ErrorCode.OPERATION_ERROR,
                    "投稿标识已用于其他内容，请重新发起投稿");
            return true;
        }

        String coverUrl = minioUtil.updateCover(cover);
        Video video = new Video();
        video.setUserId(userId);
        video.setTitle(title);
        video.setDescription(description);
        video.setType(type);
        video.setDuration(duration);
        video.setCategoryId(categoryId);
        video.setCoverUrl(coverUrl);
        video.setFileUrl(fileUrl);
        video.setTags(tags);
        video.setVideoId(videoId);
        // Match CommentServiceImpl: write wall-clock timestamps via JDBC storage zone instead of DB CURRENT_TIMESTAMP (UTC).
        Date now = new Date();
        video.setCreateTime(now);
        video.setUpdateTime(now);

        // 保存视频
        boolean resultVideo = this.save(video);
        ThrowUtils.throwIf(!resultVideo, ErrorCode.SYSTEM_ERROR);

        // 保存视频统计
        VideoStats videoStats = new VideoStats();
        videoStats.setVideoId(video.getVideoId());
        boolean resultVideoStats = videoStatsService.save(videoStats);
        ThrowUtils.throwIf(!resultVideoStats, ErrorCode.SYSTEM_ERROR);

        boolean updated = userStatsService.lambdaUpdate().setSql("video_count = video_count + 1").eq(UserStats::getUserId, videoSubmitRequest.getUserId()).update();
        ThrowUtils.throwIf(!updated, ErrorCode.SYSTEM_ERROR, "更新用户投稿统计失败");

        // 布隆过滤器添加视频 id
        BitMapBloomUtil.add(video.getVideoId().toString());
        return true;
    }



    @Override
    public List<VideoListResponse> getVideoList(Integer current, Integer pageSize) {
        if (current == null || current <= 0) {
            return Collections.emptyList(); // 无效页码返回空列表
        }

        // 2. 动态调整 pageSize
        // - 第一页（current=1）加载 11 条
        // - 后续页（current>1）加载 15 条
        int dynamicPageSize = (current == 1) ? 11 : 15;

        // 3. 计算偏移量（offset）
        // - 第一页：offset=0（返回 0~10，共11条）
        // - 第二页：offset=11（跳过前11条，返回 11~25，共15条）
        // - 第三页：offset=26（跳过前26条，返回 26~40，共15条）
        int offset = (current == 1) ? 0 : 11 + (current - 2) * 15;
        System.out.println("offset: " + offset + ", dynamicPageSize: " + dynamicPageSize);
        return videoMapper.selectVideoWithStats(offset, dynamicPageSize);
    }


    public List<OnlineBulletResponse> getVideoBullets(Long videoId) {
        return bulletService.getBulletList(videoId);
    }

    public List<VideoListResponse> getRecommendVideos(Integer categoryId, Long videoId) {
        return videoMapper.recommendVideoList(categoryId, videoId);
    }


    @Override
    public VideoResponse videoDetail(VideoActionRequest videoActionRequest) {

        // 校验视频是否存在 通过Bloom过滤器 防止缓存穿透
        ThrowUtils.throwIf(!BitMapBloomUtil.contains(videoActionRequest.getVideoId().toString()), ErrorCode.VIDEO_NOT_FOUND_ERROR);

        // 获取视频详情
        var video = videoMapper.detailSource(videoActionRequest.getVideoId());
        ThrowUtils.throwIf(video == null, ErrorCode.VIDEO_NOT_FOUND_ERROR);

        // 增加视频观看次数 使用原子操作更新 VideoStats
        boolean updated = videoStatsService.lambdaUpdate().setSql("view_count = view_count + 1").eq(VideoStats::getVideoId, videoActionRequest.getVideoId()).update();
        ThrowUtils.throwIf(!updated, ErrorCode.SYSTEM_ERROR, "更新视频统计失败");

        String key = "videoDetails:" + video.videoId();
        var snapshot = stringRedisTemplate.<String,String>opsForHash().entries(key);
        var details = cachedDetails(video, snapshot);
        if (details == null) return publicVideoDetail(videoActionRequest, video);
        stringRedisTemplate.expire(key, VideoConstant.VIDEO_DETAIL_DAYS, TimeUnit.DAYS);
        return detailResponse(videoActionRequest, video, details);
    }


    private VideoResponse publicVideoDetail(VideoActionRequest videoActionRequest, VideoMapper.DetailSource video) {

        // 获取视频详情
        VideoDetailsResponse videoDetails = videoMapper.getVideoDetails(videoActionRequest.getVideoId());
        ThrowUtils.throwIf(videoDetails == null, ErrorCode.VIDEO_NOT_FOUND_ERROR);


        //判断热点视频
        QueryWrapper<VideoStats> videoStatsQueryWrapper = new QueryWrapper<>();
        videoStatsQueryWrapper.eq("video_id", videoActionRequest.getVideoId());
        VideoStats videoStats = videoStatsService.getOne(videoStatsQueryWrapper);
        ThrowUtils.throwIf(videoStats == null, ErrorCode.VIDEO_NOT_FOUND_ERROR);
        if (videoStats.getViewCount() >= VideoConstant.HOT_VIDEO_VIEW_COUNT) {
            Map<String, String> redisVideoDetails = new HashMap<>();
            redisVideoDetails.put("sourceVersion", String.valueOf(video.updateTime().getTime()));
            redisVideoDetails.put("videoId", String.valueOf(videoDetails.getVideoId()));
            redisVideoDetails.put("fileUrl", videoDetails.getFileUrl());
            redisVideoDetails.put("userId", String.valueOf(videoDetails.getUserId()));
            redisVideoDetails.put("title", videoDetails.getTitle());
            redisVideoDetails.put("type", String.valueOf(videoDetails.getType()));
            redisVideoDetails.put("duration", String.valueOf(videoDetails.getDuration()));
            redisVideoDetails.put("tags", videoDetails.getTags());
            redisVideoDetails.put("description", videoDetails.getDescription());
            redisVideoDetails.put("createTime", String.valueOf(videoDetails.getCreateTime().getTime()));
            redisVideoDetails.put("viewCount", String.valueOf(videoDetails.getViewCount()));
            redisVideoDetails.put("bulletCount", String.valueOf(videoDetails.getBulletCount()));
            redisVideoDetails.put("likeCount", String.valueOf(videoDetails.getLikeCount()));
            redisVideoDetails.put("coinCount", String.valueOf(videoDetails.getCoinCount()));
            redisVideoDetails.put("favoriteCount", String.valueOf(videoDetails.getFavoriteCount()));
            redisVideoDetails.put("commentCount", String.valueOf(videoDetails.getCommentCount()));
            stringRedisTemplate.opsForHash().putAll("videoDetails:" + videoActionRequest.getVideoId().toString(), redisVideoDetails);
            stringRedisTemplate.expire("videoDetails:" + videoActionRequest.getVideoId().toString(), VideoConstant.VIDEO_DETAIL_DAYS, TimeUnit.DAYS);

        }
        return detailResponse(videoActionRequest, video, videoDetails);
    }

    private static VideoDetailsResponse cachedDetails(VideoMapper.DetailSource video, Map<String, String> snapshot) {
        if (snapshot == null || !String.valueOf(video.updateTime().getTime()).equals(snapshot.get("sourceVersion"))
                || !video.videoId().toString().equals(snapshot.get("videoId"))
                || !video.userId().toString().equals(snapshot.get("userId"))
                || !snapshot.keySet().containsAll(List.of("fileUrl","title","tags","description"))) return null;
        VideoDetailsResponse videoDetails = new VideoDetailsResponse();
        videoDetails.setVideoId(video.videoId());
        videoDetails.setUserId(video.userId());
        videoDetails.setFileUrl(snapshot.get("fileUrl"));
        videoDetails.setTitle(snapshot.get("title"));
        videoDetails.setTags(snapshot.get("tags"));
        videoDetails.setDescription(snapshot.get("description"));
        videoDetails.setNickname(video.nickname());
        videoDetails.setAvatar(video.avatar());
        try {
            videoDetails.setType(Integer.parseInt(snapshot.get("type")));
            double duration = Double.parseDouble(snapshot.getOrDefault("duration", ""));
            if (!Double.isFinite(duration)) return null;
            videoDetails.setDuration(duration);
            videoDetails.setCreateTime(new Date(Long.parseLong(snapshot.get("createTime"))));
            videoDetails.setViewCount(Integer.parseInt(snapshot.get("viewCount")));
            videoDetails.setBulletCount(Integer.parseInt(snapshot.get("bulletCount")));
            videoDetails.setLikeCount(Integer.parseInt(snapshot.get("likeCount")));
            videoDetails.setCoinCount(Integer.parseInt(snapshot.get("coinCount")));
            videoDetails.setFavoriteCount(Integer.parseInt(snapshot.get("favoriteCount")));
            videoDetails.setCommentCount(Integer.parseInt(snapshot.get("commentCount")));
        } catch (NumberFormatException malformed) {
            return null;
        }
        return videoDetails;
    }

    private VideoResponse detailResponse(VideoActionRequest videoActionRequest, VideoMapper.DetailSource video, VideoDetailsResponse videoDetails) {
        // 封装响应对象
        VideoResponse videoResponse = new VideoResponse();
        videoResponse.setVideoDetailsResponse(videoDetails);
        videoResponse.setTripleActionResponse(getTripleActionResponse(videoActionRequest));
        videoResponse.setOnlineBulletList(Boolean.FALSE.equals(videoActionRequest.getIncludeBullets()) ? java.util.List.of() : getVideoBullets(videoActionRequest.getVideoId()));
        videoResponse.setVideoRecommendListResponse(getRecommendVideos(video.categoryId(), video.videoId()));
        videoResponse.setFollow(followService.getFollowType(videoActionRequest.getUserId(), video.userId()));

        return videoResponse;
    }

    @Override
    public TripleActionResponse interactions(long videoId) {
        var request = new VideoActionRequest();
        request.setUserId(currentUser.requireUserId());
        request.setVideoId(videoId);
        videoLookup.requirePublished(videoId);
        return getTripleActionResponse(request);
    }

    public TripleActionResponse getTripleActionResponse(VideoActionRequest videoActionRequest) {
        TripleActionResponse tripleActionResponse = new TripleActionResponse();
        // 是否点赞
        if (videoActionRequest.getUserId() != null) {
            // 判断是否点赞
            Like likeVideo = likeService.lambdaQuery().eq(Like::getVideoId, videoActionRequest.getVideoId()).eq(Like::getUserId, videoActionRequest.getUserId()).one();
            if (likeVideo != null) {
                tripleActionResponse.setLikeId(likeVideo.getLikeId());
            }

            // 是否收藏
            Favorite favoriteVideo = favoriteService.lambdaQuery().eq(Favorite::getVideoId, videoActionRequest.getVideoId()).eq(Favorite::getUserId, videoActionRequest.getUserId()).one();
            if (favoriteVideo != null) {
                tripleActionResponse.setFavoriteId(favoriteVideo.getFavoriteId());
            }

            // 是否投币
            Coin coinVideo = coinService.lambdaQuery().eq(Coin::getVideoId, videoActionRequest.getVideoId()).eq(Coin::getUserId, videoActionRequest.getUserId()).one();
            if (coinVideo != null) {
                tripleActionResponse.setCoin(true);
            }
        }
        return tripleActionResponse;
    }

    @Override
    public List<VideoListResponse> getSubmitVideoList(Long uid) {
        return videoMapper.getSubmitVideoList(uid);
    }

    @Override
    public List<VideoListResponse> getCategoryVideoList(Integer categoryId) {
        return videoMapper.getCategoryVideoList(categoryId);
    }



    @Override
    @Transactional(rollbackFor = Exception.class)
    public TripleActionResponse tripleAction(VideoActionRequest videoActionRequest) {
        ThrowUtils.throwIf(videoActionRequest == null || videoActionRequest.getVideoId() == null
                || videoActionRequest.getVideoId() <= 0, ErrorCode.PARAMS_ERROR);
        // 1. 校验用户和视频
        Long vid = videoActionRequest.getVideoId();
        Long uid = currentUser.requireMatchingUser(videoActionRequest.getUserId());

        videoLookup.lockPublished(vid);

        User user = userService.lambdaQuery().eq(User::getUserId, uid).one();

        UserStats userStats = userStatsService.lambdaQuery().eq(UserStats::getUserId, uid).one();

        ThrowUtils.throwIf(user == null, ErrorCode.USER_NOT_EXISTS);

        // 2. 分别检查已有互动；仅新增投币时检查余额。
        boolean hasLiked = likeService.lambdaQuery().eq(Like::getVideoId, vid).eq(Like::getUserId, uid).exists();
        boolean hasFavorite = favoriteService.lambdaQuery().eq(Favorite::getVideoId, vid).eq(Favorite::getUserId, uid).exists();
        boolean hasCoined = coinService.lambdaQuery().eq(Coin::getVideoId, vid).eq(Coin::getUserId, uid).exists();
        ThrowUtils.throwIf(!hasCoined && (userStats == null || userStats.getCoinCount() == null
                || userStats.getCoinCount() < 1), ErrorCode.USER_COIN_ERROR);

        // 3. 执行三连操作
        TripleActionResponse response = new TripleActionResponse();
        Snowflake snowflake = IdUtil.getSnowflake(SnowflakeConstant.WORKER_ID, SnowflakeConstant.DATA_CENTER_ID);
        LambdaUpdateWrapper<VideoStats> statsUpdate = new LambdaUpdateWrapper<VideoStats>().eq(VideoStats::getVideoId, vid);

        // 点赞
        if (!hasLiked) {
            Like like = new Like();
            like.setVideoId(vid);
            like.setUserId(uid);
            like.setLikeId(snowflake.nextId());
            try {
                ThrowUtils.throwIf(!likeService.save(like), ErrorCode.SYSTEM_ERROR);
            } catch (DuplicateKeyException duplicate) {
                throw new BusinessException(ErrorCode.OPERATION_ERROR, "互动状态已变化，请刷新后重试");
            }
            response.setLikeId(like.getLikeId());
            statsUpdate.setSql("like_count = like_count + 1");
        }

        // 收藏
        if (!hasFavorite) {
            Favorite favorite = new Favorite();
            favorite.setVideoId(vid);
            favorite.setUserId(uid);
            favorite.setFavoriteId(snowflake.nextId());
            try {
                ThrowUtils.throwIf(!favoriteService.save(favorite), ErrorCode.SYSTEM_ERROR);
            } catch (DuplicateKeyException duplicate) {
                throw new BusinessException(ErrorCode.OPERATION_ERROR, "互动状态已变化，请刷新后重试");
            }
            response.setFavoriteId(favorite.getFavoriteId());
            statsUpdate.setSql("favorite_count = favorite_count + 1");
        }

        // 投币（原子扣减）
        if (!hasCoined) {
            Coin coin = new Coin();
            coin.setVideoId(vid);
            coin.setUserId(uid);
            coin.setCoinId(snowflake.nextId());
            try {
                ThrowUtils.throwIf(!coinService.save(coin), ErrorCode.SYSTEM_ERROR);
            } catch (DuplicateKeyException duplicate) {
                throw new BusinessException(ErrorCode.OPERATION_ERROR, "互动状态已变化，请刷新后重试");
            }

            boolean coinDeducted = userStatsService.lambdaUpdate().setSql("coin_count = coin_count - 1")
                    .eq(UserStats::getUserId, uid).gt(UserStats::getCoinCount, 0).update();
            ThrowUtils.throwIf(!coinDeducted, ErrorCode.USER_COIN_ERROR, "投币失败，硬币不足");

            response.setCoin(true);
            statsUpdate.setSql("coin_count = coin_count + 1");
        }

        // 4. 更新视频统计
        if (hasLiked && hasFavorite && hasCoined) {
            throw new BusinessException(ErrorCode.OPERATION_ERROR, "您已经三连过了");
        }
        boolean statsUpdated = videoStatsService.update(statsUpdate);
        ThrowUtils.throwIf(!statsUpdated, ErrorCode.SYSTEM_ERROR, "更新视频统计失败");

        return response;
    }

    @Override
    public List<FavoriteVideoResponse> getFavoriteVideoList(Long userId) {
        return videoMapper.getFavoriteVideoList(userId);
    }

    @Override
    public List<VideoListResponse> getLikeVideoList(Long userId) {
        return videoMapper.getLikeVideoList(userId);
    }

    @Override
    public List<VideoListResponse> getCoinVideoList(Long userId) {
        return videoMapper.getCoinVideoList(userId);
    }

}
