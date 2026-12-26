package com.orangecode.tianmu.utils;

import jakarta.annotation.Resource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.InputStream;
import java.util.UUID;






import cn.hutool.core.util.StrUtil;
import io.minio.*;


import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.multipart.MultipartFile;

@Service
@Slf4j
public class MinioUtil {

    @Resource
    private MinioClient minioClient;
    @Resource private JdbcTemplate db;
    @Resource private PlatformTransactionManager transactions;

    @Scheduled(fixedDelay = 60000, initialDelay = 60000)
    public void retryCoverCleanup() {
        for (String key : db.queryForList("SELECT object_name FROM cover_cleanup WHERE retry_at<=CURRENT_TIMESTAMP(3) ORDER BY retry_at LIMIT 20", String.class)) {
            if (db.update("UPDATE cover_cleanup SET retry_at=TIMESTAMPADD(MINUTE,5,CURRENT_TIMESTAMP(3)) WHERE object_name=? AND retry_at<=CURRENT_TIMESTAMP(3)", key) == 0)
                continue;
            try {
                if (db.queryForList("SELECT video_id FROM video WHERE cover_url=? LIMIT 1", downloadUrl(key)).isEmpty())
                    removeCover(key);
                db.update("DELETE FROM cover_cleanup WHERE object_name=?",key);
            } catch (Exception failure) {
                log.warn("cover_cleanup_retry_failed object={}", key, failure);
            }
        }
    }

    private void removeCover(String key) throws Exception {
        minioClient.removeObject(RemoveObjectArgs.builder().bucket(bucketName).object(key).build());
    }

    @Value("${minio.bucket-name}")
    private String bucketName;

    @Value("${minio.url}")
    private String url;


    /**
     * @MethodName ensureBucketExists
     * @Description 确保桶存在
     * @param: bucketName
     * @return: boolean
     * @Date 2025/4/10 15:30
     */
    public boolean ensureBucketExists() {
        try {
            boolean exists = minioClient.bucketExists(BucketExistsArgs.builder().bucket(bucketName).build());
            if (!exists) {
                minioClient.makeBucket(MakeBucketArgs.builder().bucket(bucketName).build());
            }
            return true; // 无论是否新建，只要最终桶存在即返回true
        } catch (Exception e) {
            throw new RuntimeException("Bucket操作失败", e);
        }
    }


    /**
     * @MethodName downloadUrl
     * @Description 获取下载链接
     * @param: fileName
     * @return: String
     * @Date 2025/4/10 15:31
     */
    public String downloadUrl(String fileName) {
        return url + StrUtil.SLASH + bucketName + StrUtil.SLASH + fileName;
    }


    /**
     * @MethodName updateCover
     * @Description 上传封面
     * @param: file
     * @return: String
     * @Date 2025/4/10 15:32
     */
    public String updateCover(MultipartFile file) throws Exception {
        ensureBucketExists();
        String fileSuffix = file.getOriginalFilename().substring(file.getOriginalFilename().lastIndexOf(".") + 1);
        String id = UUID.randomUUID().toString();
        String fileName = id + "." + fileSuffix;
        String contentType = new ContentTypeUtil().getType(fileSuffix);
        try (InputStream inputStream = file.getInputStream()) {
            // MinIO may persist the object even if the PUT response never reaches us.
            if (TransactionSynchronizationManager.isSynchronizationActive()) {
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override public void afterCompletion(int status) {
                        if (status != STATUS_ROLLED_BACK) return;
                        try {
                            removeCover(fileName);
                        } catch (Exception failure) {
                            log.warn("cover_rollback_cleanup_failed bucket={} object={}", bucketName, fileName, failure);
                            // The posting transaction has already rolled back.
                            var retry = new TransactionTemplate(transactions);
                            retry.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
                            try {
                                retry.executeWithoutResult(tx -> db.update("INSERT INTO cover_cleanup(object_name) VALUES(?)", fileName));
                            } catch (RuntimeException unavailable) {
                                log.error("cover_cleanup_enqueue_failed object={}", fileName, unavailable);
                            }
                        }
                    }
                });
            }
            minioClient.putObject(PutObjectArgs.builder().bucket(bucketName).object(fileName).stream(inputStream, file.getSize(), -1).contentType(contentType).build());
        } catch (Exception e) {
            throw new RuntimeException("文件上传失败", e);
        }
        return downloadUrl(fileName);
    }


}
