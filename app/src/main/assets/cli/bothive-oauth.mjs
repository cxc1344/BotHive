// Isolated from the bridge so Node applies only the selected provider's proxy.
// No terminal output. Only the parent private IPC channel receives credentials.
import { createSiwcOAuth } from './bothive-siwc.mjs'
const controller = new AbortController()
const { signal } = controller

process.on('disconnect', () => { controller.abort(); process.exit(1) })
process.on('SIGTERM', () => { controller.abort(); process.exit(1) })
const send = msg => new Promise((resolve,reject) => process.send(msg, e => e ? reject(e) : resolve()))
const notify = url => send({url})
async function main({method,action,host,grant}) {
  if (method === 'pi') {
    const {openaiCodexOAuth:oauth} = await import('./pi-openai-codex.mjs')
    if (action === 'login') {
      grant = await oauth.login({
        signal,
        notify(event) { if (event.type === 'auth_url') void notify(event.url) },
        prompt(p) {
          if (p.type === 'select') return Promise.resolve('browser')
          // Never ask for a raw pasted code. Only the SDK's state-checked callback wins.
          return new Promise((_,reject) => {
            const s = p.signal || signal
            if (s.aborted) reject(s.reason)
            else s.addEventListener('abort',()=>reject(s.reason),{once:true})
          })
        }
      }, {agentName:'bothive'})
    } else {
      const next = await oauth.refresh(grant,signal)
      if (grant.accountId !== next.accountId) throw new Error()
      grant = next
    }
    return {grant}
  }
  const auth = createSiwcOAuth({
    getHostId: () => host,
    store: {
      load: () => grant || null,
      save: async next => {
        grant = next
        if (action === 'refresh') await send({rotation:next})
      },
      clear: async () => {
        grant = null
        if (action === 'refresh') await send({invalidated:true})
      }
    }
  })
  if (action === 'logout') { await auth.signOut(); return {done:true} }
  if (action === 'login') {
    const result = await auth.signIn({notify,signal})
    if (!result.planEnabled) {
      await auth.signOut().catch(()=>{})
      throw {code:'siwc_plan_permission_missing'}
    }
  }
  await auth.token(signal)
  return {grant}
}
process.once('message', async request => {
  try { await send(await main(request)) }
  catch (e) {
    const kind = ['EADDRINUSE','siwc_plan_permission_missing','siwc_access_denied','siwc_timeout','siwc_revocation_unconfirmed'].includes(e?.code) ? e.code : 'provider_failed'
    await send({error:kind})
  } finally { process.exit(0) }
})
