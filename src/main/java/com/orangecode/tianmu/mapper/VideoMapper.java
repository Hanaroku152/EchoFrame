package com.orangecode.tianmu.mapper;


import java.util.List;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.orangecode.tianmu.model.entity.Video;
import com.orangecode.tianmu.model.vo.video.FavoriteVideoResponse;
import com.orangecode.tianmu.model.vo.video.VideoDetailsResponse;
import com.orangecode.tianmu.model.vo.video.VideoListResponse;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;


@Mapper
public interface VideoMapper extends BaseMapper<Video> {
    @Insert("INSERT INTO video_submission (user_id, submission_key, request_hash, video_id) VALUES (#{owner}, #{key}, #{hash}, #{videoId})")
    int claimSubmission(@Param("owner") long owner, @Param("key") String key, @Param("hash") String hash, @Param("videoId") long videoId);

    @Select("SELECT request_hash FROM video_submission WHERE user_id=#{owner} AND submission_key=#{key}")
    String submissionHash(@Param("owner") long owner, @Param("key") String key);



    List<VideoListResponse> selectVideoWithStats(@Param("current") Integer current, @Param("pageSize") Integer pageSize);


    List<VideoListResponse> recommendVideoList(@Param("categoryId") Integer categoryId, @Param("videoId") Long vid);

    record DetailSource(Long videoId, Long userId, Integer categoryId, java.util.Date updateTime,
                        String nickname, String avatar) {}

    @Select("""
            SELECT v.video_id, v.user_id, v.category_id, v.update_time, u.nickname, u.avatar
            FROM video v JOIN `user` u ON u.user_id=v.user_id AND u.is_delete=0
            WHERE v.video_id=#{videoId} AND v.status=2 AND v.is_delete=0
            """)
    DetailSource detailSource(Long videoId);

    VideoDetailsResponse getVideoDetails(Long videoId);


    List<VideoListResponse> getSubmitVideoList(Long videoId);


    List<VideoListResponse> getCategoryVideoList(Integer categoryId);


    List<VideoListResponse> getLikeVideoList(Long userId);

    List<VideoListResponse> getCoinVideoList(Long userId);

    List<FavoriteVideoResponse> getFavoriteVideoList(Long userId);
}




