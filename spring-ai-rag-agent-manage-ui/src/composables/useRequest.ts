import { ref } from 'vue'
import { ApiError } from '@/api/http'

/**
 * 轻量请求编排（M5-T3）：loading / error / run / retry。
 * 仅用于首页、知识库列表、文档列表；分页/选择/轮询等业务副作用仍留在页面，
 * 页面在 run() 返回数据后自行处理，避免抽公共层把 AC4 的时序改坏。
 *
 * run({silent:true}) 供文档列表轮询使用：不切换 loading，但错误仍记录。
 */
export function useRequest<T>(fetcher: () => Promise<T>) {
  const data = ref<T | null>(null)
  const loading = ref(false)
  const error = ref<string | null>(null)

  async function run(options: { silent?: boolean } = {}): Promise<T | undefined> {
    if (!options.silent) {
      loading.value = true
    }
    error.value = null
    try {
      const result = await fetcher()
      data.value = result
      return result
    } catch (e) {
      error.value = e instanceof ApiError ? e.message : '请求失败，请稍后重试'
      return undefined
    } finally {
      if (!options.silent) {
        loading.value = false
      }
    }
  }

  const retry = () => run()

  return { data, loading, error, run, retry }
}