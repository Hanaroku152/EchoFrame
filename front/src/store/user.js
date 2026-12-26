import { defineStore } from "pinia";
import { fetchFocus, fetchUnfocus, fetchLogout } from "@/api/user";
import { ElMessage } from "element-plus";
import { TIANMU_USER, TIANMU_LOGIN } from "@/lib/config"
import { hasAuthToken, readStoredUser } from "@/lib/auth"
import { shouldExpireSession } from '@/lib/auth-session.mjs'
export const useUserStore = defineStore("user", {
  state: () => ({
    // 当前用户
    user: process.env.VUE_APP_PAGES === 'true' ? { ...require('@/pages/identity').visitor } : readStoredUser(),
    sessionExpired: false,
    // 控制登录注册对话框的显示与隐藏
    dialogVisible: false,
  }),
  getters: {
    // 登录态只由网站自己的认证 token 决定，避免布尔标记与凭证脱节。
    isLogin: (state) => process.env.VUE_APP_PAGES === 'true' || hasAuthToken(state.user),
  },
  actions: {
    login(user) {
      // 登录后，持久化用户信息
      localStorage.setItem(TIANMU_USER, JSON.stringify(user));
      this.sessionExpired = false;
      this.user = user;
    },
    async handleLogout() {
      const { userId, token } = this.user;
      try {
        const res = await fetchLogout(userId, token);
        if (res.code === 200 && shouldExpireSession(token, this.user.token, readStoredUser().token)) {
          this.logout();
          ElMessage.success("退出成功");
        }
      } catch (error) {
        ElMessage.error("退出失败：" + error);
      }
    },
    logout() {
      // 退出登录，清除用户信息
      this.sessionExpired = false;
      localStorage.removeItem(TIANMU_USER);
      localStorage.removeItem(TIANMU_LOGIN);
      this.user = {};
    },
    expireSession(failedToken) {
      if (!shouldExpireSession(failedToken, this.user.token, readStoredUser().token)) return false;
      this.sessionExpired = true;
      localStorage.removeItem(TIANMU_USER);
      localStorage.removeItem(TIANMU_LOGIN);
      this.user = {};
      return true;
    },
    syncStoredUser(raw) {
      if (process.env.VUE_APP_PAGES === 'true') return;
      this.sessionExpired = false;
      this.user = readStoredUser(raw);
    },
    async handleFocusAction(userId, creatorId, focusType) {
      if (![0, 1, 2].includes(focusType) || creatorId == null || userId == null ||
          String(userId) !== String(this.user.userId) || String(userId) === String(creatorId)) return;
      const token = this.user.token;
      if (!token || token !== readStoredUser().token) return;
      try {
        const follow = focusType === 0;
        const res = await (follow ? fetchFocus : fetchUnfocus)(userId, creatorId, token);
        const stored = readStoredUser();
        if (res.code !== 200 || res.data !== true || token !== this.user.token || token !== stored.token) return;
        this.user.following = Math.max(0, (Number(stored.following) || 0) + (follow ? 1 : -1));
        localStorage.setItem(TIANMU_USER, JSON.stringify({ ...stored, following: this.user.following }));
        ElMessage.success(follow ? "关注成功" : "已取消关注");
        return res;
      } catch (error) {
        if (token === this.user.token) console.error("关注操作失败", error);
      }
    },
    updateDialogVisible(val) {
      this.dialogVisible = val;
    },
    updateUserCoin(token) {
      const stored = readStoredUser();
      if (!token || token !== this.user.token || token !== stored.token) return;
      this.user.coinCount = Math.max(0, Number(stored.coinCount || 0) - 1);
      localStorage.setItem(TIANMU_USER, JSON.stringify({ ...stored, coinCount: this.user.coinCount }));
    },
    syncCoinCount(count) {
      if (this.user.coinCount === count) return;
      this.user.coinCount = count;
      localStorage.setItem(TIANMU_USER, JSON.stringify(this.user));
    },
    updateVideoCount(token) {
      const stored = readStoredUser();
      if (!token || token !== this.user.token || token !== stored.token) return;
      this.user.videoCount = (Number(stored.videoCount) || 0) + 1;
      localStorage.setItem(TIANMU_USER, JSON.stringify({ ...stored, videoCount: this.user.videoCount }));
    }
  },
});
