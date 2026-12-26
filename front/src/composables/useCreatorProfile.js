import { computed, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { fetchUserInfo } from '@/api/user'
import { useUserStore } from '@/store/user'

export function useCreatorProfile(creatorId) {
  const users = useUserStore()
  const userInfo = ref({})
  const followingPending = ref(false)
  const refresh = ref(0)

  watch([creatorId, () => users.user.userId, () => users.user.token, refresh],
    async ([id, viewer], _, onCleanup) => {
      userInfo.value = id != null && String(id) === String(userInfo.value.userId)
        ? { ...userInfo.value, follow: undefined }
        : {}
      followingPending.value = false
      if (id == null) return
      const controller = new AbortController()
      onCleanup(() => controller.abort())
      try {
        const { code, data } = await fetchUserInfo(viewer, id, controller.signal)
        if (!controller.signal.aborted && code === 200 && data?.userId != null && String(data.userId) === String(id)) {
          userInfo.value = data
        }
      } catch (error) {
        if (!controller.signal.aborted) ElMessage.error(error)
      }
    }, { immediate: true, flush: 'sync' })

  const focusText = computed(() => {
    const { userId, follow } = userInfo.value
    if (userId == null || String(userId) !== String(creatorId()) ||
        String(userId) === String(users.user.userId)) return ''
    return [0, 1, 2].includes(follow) ? ['+ 关注', '已关注', '已互粉'][follow] : ''
  })

  async function handleFocus() {
    if (!focusText.value || followingPending.value) return
    if (!users.isLogin) return ElMessage.warning('请先登录')
    const profile = userInfo.value
    followingPending.value = true
    try {
      const res = await users.handleFocusAction(users.user.userId, profile.userId, profile.follow)
      if (res?.code === 200 && String(profile.userId) === String(creatorId())) refresh.value++
    } finally {
      if (profile === userInfo.value) followingPending.value = false
    }
  }

  return { userInfo, focusText, followingPending, handleFocus }
}
