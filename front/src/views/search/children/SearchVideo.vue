<template>
  <div class="search-video">
    <div class="search-page i_wrapper">
      <div
        class="container"
        :style="
          videoList.length === 0 && !loading
            ? 'grid-template-columns: unset;justify-content: center;'
            : ''
        "
      >
        <el-empty
          v-if="videoList.length === 0 && !loading"
          description="暂无视频"
        />

        <template v-else
          ><VideoCard
            v-for="item in videoList"
            :key="item.videoId"
            :item="item"
            :isLoading="loading"
            dataType="search"
          ></VideoCard
        ></template>
      </div>
    </div>
  </div>
</template>

<script>
import VideoCard from "@/components/VideoCard/VideoCard.vue";
import { fetchSearchVideo } from "@/api/user";
import { useSearchResults } from "@/composables/useSearchResults.mjs";
export default {
  name: "SearchVideo",
  components: {
    VideoCard,
  },
  props: { keyword: String },
  setup(props) {
    const { results, loading } = useSearchResults(() => props.keyword, fetchSearchVideo);
    return { videoList: results, loading };
  },
};
</script>

<style scoped>
.search-page {
  padding-bottom: 30px !important;
  margin-top: 30px !important;
  position: relative;
}

.container {
  grid-gap: 20px;
  display: grid;
  position: relative;
  width: 100%;
}

@media (max-width: 1399.9px) {
  .container {
    grid-column: span 4;
    grid-template-columns: repeat(4, 1fr);
  }
}

@media (min-width: 1400px) {
  .container {
    grid-column: span 5;
    grid-template-columns: repeat(5, 1fr);
  }
}

@media (min-width: 1700px) {
  .container {
    grid-column: span 6;
    grid-template-columns: repeat(6, 1fr);
  }
}

@media (min-width: 2200px) {
  .container {
    grid-column: span 7;
    grid-template-columns: repeat(7, 1fr);
  }
}
</style>
