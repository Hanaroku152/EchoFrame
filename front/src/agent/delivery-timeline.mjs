// Keep the existing turn order, including local commands and folded clarification replies.
export function mergeTimeline(turns, deliveries) {
  if (!deliveries?.length) return turns
  const rows = [...new Map(deliveries.map(row => [row.key, row])).values()]
    .sort((a, b) => Date.parse(a.at) - Date.parse(b.at) || a.key.localeCompare(b.key))
  const result = []
  let i = 0
  for (const turn of turns) {
    const at = Date.parse(turn.snapshot?.createdAt)
    while (i < rows.length && Date.parse(rows[i].at) < at) result.push(rows[i++])
    result.push(turn)
  }
  return result.concat(rows.slice(i))
}

export function replyCandidates(timeline, message) {
  if (!timeline.at(-1)?.canReply || !/^(?:请|帮我|你|再)*(?:查一下|查查|怎么改|为什么|怎么处理|分析一下|看看)(?:这个|这条|这条提醒|这个问题)?[？?！!。]*$/.test(message)) return []
  return [...new Map(timeline.filter(d => d.canReply).map(d => [d.finding,d])).values()]
}

const findingTask = /^(?:只分析视频\d+的视频内容，查证原因并建议如何修改|为视频\d+生成智能(评论|弹幕)草稿)。附带的原话[^\n]*(?:\n创作者追问：([\s\S]+))?$/

export function findingQuestion(message) {
  const match = findingTask.exec(message)
  if (!match) return message
  return match[2] || (match[1] ? '帮我起草' + match[1] : '帮我查一下这个问题')
}

export function timestamp(ms) {
  return [Math.floor(ms/60000), Math.floor(ms/1000)%60].map(n => String(n).padStart(2,'0')).join(':')
}

export function sampleSeconds(note) {
  if (!/^[1-9]\d{0,18}$/.test(note.videoId) || !Array.isArray(note.sampledAtMs)) return []
  return [...new Set(note.sampledAtMs.filter(ms => Number.isSafeInteger(ms) && ms >= 0).map(ms => Math.floor(ms / 1000)))]
}

export function findingAnswer(message, text, hasVideo = false) {
  if ((!hasVideo && !findingTask.test(message)) || text.includes('```')) return { text }
  const parts = text.split(/\r?\n(?:#{1,4} )?(?:\*\*)?依据[：:]?(?:\*\*)?[：:]?[ \t]*\r?\n/)
  if (parts.length !== 2 || !parts.every(part => part.trim())) return { text }
  return { text: parts[0].trim(), evidence: parts[1].trim() }
}
