package com.upcpocket.app.ui.learning

import android.net.Uri

internal object ZhihuishuPages {
    const val center = "https://hike-teaching-center.polymas.com/custom-stu-hike/agent-course-hike/ai-course-center"
    private const val examHost = "onlineexamh5new.zhihuishu.com"
    fun pendingList(recruit: String) = "https://$examHost/stuExamWeb.html#/webExamList?eid=$recruit"
    fun courseTasks(course: String) = "https://hike-teaching-center.polymas.com/custom-agent-course-full/$course/stu/task"
    val courseKey = Regex("[a-zA-Z0-9_-]{1,80}")

    val origins = setOf("https://hike-teaching-center.polymas.com", "https://$examHost", "https://examh5.zhihuishu.com")
    val digits = Regex("[0-9]{1,20}")

    fun canNavigate(raw: String): Boolean {
        val uri = Uri.parse(raw)
        if (uri.scheme != "https" || uri.userInfo != null || uri.port !in setOf(-1, 443)) return false
        return when (uri.host) {
            "login.zhihuishu.com", "passport.zhihuishu.com", "hub.polymas.com",
            "onlineh5.zhihuishu.com", "onlineweb.zhihuishu.com" -> true
            "cas.upc.edu.cn" -> com.upcpocket.app.upcauth.ZhihuishuInstitutionAuth.isInstitutionEntry(raw)
            "upcsso.zhihuishu.com" -> uri.path == "/authorize"
            "oauth.zhihuishu.com" -> uri.path == "/authorize"
            "www.zhihuishu.com" -> uri.path == "/"
            "oc.zhihuishu.com" -> uri.path == "/oauth/callback/upc"
            "cloudapi.polymas.com" -> uri.path in setOf("/oauth/login/ssoLogin","/oauth/login/checkLogin")
            "hike-teaching-center.polymas.com" -> uri.path?.endsWith("/agent-course-hike/ai-course-center") == true ||
                uri.path in setOf("/", "/custom-stu-hike/", "/stu-hike/") ||
                uri.path.orEmpty().matches(Regex("/(?:custom-)?agent-course-full/[a-zA-Z0-9_-]{1,80}/stu/task"))
            examHost, "examh5.zhihuishu.com" -> uri.path == "/stuExamWeb.html" &&
                uri.fragment?.substringBefore('?') == "/webExamList"
            else -> false
        }
    }

    fun tlsUpgrade(raw: String): String? {
        val uri = Uri.parse(raw)
        if (uri.scheme != "http" || uri.port != -1 || uri.userInfo != null ||
            uri.host !in setOf("cas.upc.edu.cn", "upcsso.zhihuishu.com", "oc.zhihuishu.com")) return null
        return uri.buildUpon().scheme("https").build().toString().takeIf(::canNavigate)
    }

    // The official pages make the requests. Observe only the successful, named list responses.
    // No native JS interface, cookies, request bodies, answers or question data are exposed.
    val observe = """
        (() => {
          if (window.top !== window || window.pocketPendingTasks) return;
          const catalog = 'https://cloudapi.polymas.com/student-course/student/index/queryStudentCourse';
          const hosts = {'studentexam-api.zhihuishu.com':'/studentExam', 'taurusexam-api.zhihuishu.com':'/taurusExam'};
          const names = ['getStudentHomework','getStudentFinalExam','getStudentRoomExam','getStudentOfflineExam','hasMakeupExam'];
          const courses = new Map(), items = new Map();
          let total = null, seen = new Set(), homework = false, examination = false, invalid = false, other = 0;
          let identity = '';
          let examType = null, makeup = null;
          const examResponses=new Set();
          const taskPage = /\/(?:custom-)?agent-course-full\/([A-Za-z0-9_-]+)\/stu\/task$/.exec(location.pathname);
          const activityIds = new Set();
          function kind(raw) {
            try {
              const u = new URL(raw, location.href);
              if (location.host === 'hike-teaching-center.polymas.com' &&
                  u.origin+u.pathname === 'https://cloudapi.polymas.com/oauth/token/getIdentity') return 'identity';
              if (location.host === 'hike-teaching-center.polymas.com' && u.origin+u.pathname === catalog) return 'catalog';
              if (location.host === 'hike-teaching-center.polymas.com' && taskPage &&
                  u.origin+u.pathname === 'https://cloudapi.polymas.com/student-course/activityTask/list') return 'activities';
              if (!['examh5.zhihuishu.com','onlineexamh5new.zhihuishu.com'].includes(location.host) ||
                  location.hash.split('?')[0] !== '#/webExamList' || u.protocol !== 'https:' || u.port) return;
              if (u.origin+u.pathname==='https://taurusexam-api.zhihuishu.com/taurusExam/gateway/t/v1/exam/getExamType') return 'type';
              const name = u.pathname.split('/').pop();
              if (names.includes(name) && u.pathname === hosts[u.hostname]+'/gateway/t/v1/student/'+name) return name;
            } catch (_) {}
          }
          function take(k, body) {
            try {
              if (!body || (body.code < 0) || (body.status !== undefined && Number(body.status) !== 200)) return;
              if (k === 'identity') {
                const code=String(body.data?.userCode || '');
                if (body.code===200 && /^[0-9]{6,20}$/.test(code))
                  crypto.subtle.digest('SHA-256',new TextEncoder().encode(code)).then(hash=>{
                    identity=Array.from(new Uint8Array(hash),x=>x.toString(16).padStart(2,'0')).join('');
                  }).catch(()=>{});
                return;
              }
              if (k === 'catalog') {
                if (Number(body.code)!==200 && Number(body.status)!==200) return;
                const d = body.data;
                if (!Array.isArray(d?.list) || !Number.isInteger(Number(d.total)) || d.total == null || d.total < 0) return;
                total = Number(d.total);
                for (const c of d.list) {
                  const rid = String(c.recruitId || ''), name = String(c.courseName || '').trim();
                  const key = [c.courseType,c.courseId,rid].join('.');
                  if (seen.has(key)) continue;
                  seen.add(key);
                  if (['spocCourse','hikeAiCourse','aiFlippedCourse','aiNativeCourse','agent'].includes(c.courseType)) {
                    const course = String(c.courseId || '');
                    if (!/^[A-Za-z0-9_-]{1,80}$/.test(course) || !name) {invalid=true; continue;}
                    courses.set('activity:'+course,{id:course,title:name.slice(0,140),activity:true});
                    continue;
                  }
                  if (c.courseType !== 'shareCourse') {other++; continue;}
                  if (!/^[0-9]{1,20}$/.test(rid) || !name) {invalid = true;continue;}
                  courses.set(rid,{id:rid,title:name.slice(0,140),activity:false});
                }
                return;
              }
              if (k==='activities') {
                const d=body.data;
                if (Number(body.code)!==200 || !Array.isArray(d?.activityTaskList) || d.totalCount==null) return;
                for(const task of d.activityTaskList) {
                  // Types are the provider's ActivityType values used by its student TaskCardItem.
                  const type=Number(task.type), isExam=[4,10,11,12,102].includes(type);
                  const key=String(task.activityTaskId || task.topicId || '');
                  if (key) activityIds.add(type+':'+key);
                  if (!isExam && ![2,5,6,9,101].includes(type)) continue;
                  if (task.courseId!=null && String(task.courseId)!==taskPage[1]) {invalid=true;continue;}
                  const redo=[true,1,'1'].includes(task.isRedo);
                  if (!redo && [true,1,'1'].includes(task.isCompleted)) continue;
                  if ((!redo && ![false,0,'0'].includes(task.isCompleted)) || !key || !task.title) {invalid=true;continue;}
                  items.set(type+':'+key,{id:type+':'+key,title:String(task.title).slice(0,160),exam:isExam,end:task.endTime || ''});
                }
                homework = examination = Number(d.totalCount)===0 || activityIds.size>=Number(d.totalCount);
                return;
              }
              if (Number(body.status) !== 200 || !Object.prototype.hasOwnProperty.call(body,'rt')) return;
              const rt = body.rt;
              if (k === 'type') {examType=Number(rt);return;}
              if (k === 'hasMakeupExam') {if(rt!==null) makeup=Number(rt);return;}
              let list;
              if (k === 'getStudentHomework') {
                if (!Array.isArray(rt?.studentHomeworkList)) return;
                list = rt.studentHomeworkList; homework = Number(rt.next) === -1;
              } else {
                if (rt !== null && typeof rt !== 'object') return;
                list = Array.isArray(rt) ? rt : rt && Object.keys(rt).length ? [rt] : [];
                examResponses.add(k);
              }
              for (const e of list) {
                if (['getStudentRoomExam','getStudentOfflineExam'].includes(k) && [3,4].includes(Number(e.state))) continue;
                const id = String(e.examId || e.id || e.stuExamId || ''), title = String(e.examName || '').trim();
                if (!/^[0-9]{1,30}$/.test(id) || !title) {invalid=true;continue;}
                items.set(k+':'+id,{id:k+':'+id, title:title.slice(0,160), exam:k!=='getStudentHomework', end:e.endDate || ''});
              }
            } catch (_) {invalid=true;}
          }
          Object.defineProperty(window,'pocketPendingTasks',{value:() => {
            const examsDone = examination || (examType===1 && examResponses.has('getStudentFinalExam')) ||
              (examType===2 && examResponses.has('getStudentRoomExam') &&
                (makeup===0 || (makeup===1 && examResponses.has('getStudentFinalExam')))) ||
              (examType===3 && examResponses.has('getStudentOfflineExam'));
            return JSON.stringify({document:location.href,identity,courses:[...courses.values()],total,seen:seen.size,other,
              items:[...items.values()],homework,examination:examsDone,invalid});
          }});
          const xhr = XMLHttpRequest.prototype, open = xhr.open;
          xhr.open = function(method,url) {
            const k = kind(url);
            if (k) this.addEventListener('load',() => {
              if (this.status !== 200 || kind(this.responseURL) !== k) return;
              try {take(k,this.responseType === 'json' ? this.response : JSON.parse(this.responseText));} catch (_) {}
            },{once:true});
            return open.apply(this,arguments);
          };
          const original = window.fetch;
          if (original) window.fetch = function(input) {
            const k = kind(typeof input==='string'?input:input?.url);
            const result = original.apply(this,arguments);
            if (k) result.then(r => {if(r.ok && kind(r.url)===k) r.clone().json().then(b=>take(k,b)).catch(()=>{});}).catch(()=>{});
            return result;
          };
        })();
    """.trimIndent()

    const val scroll = """(() => {
      const card = Array.from(document.querySelectorAll('.course-card,#teachingActWrap .base-grid > :last-child')).pop();
      if(card) card.scrollIntoView({block:'end'});
      const scrollers=document.querySelectorAll('.el-scrollbar__wrap,#teachingActWrap');
      for (const s of scrollers) if(s.scrollHeight>s.clientHeight) {s.scrollTop=s.scrollHeight;s.dispatchEvent(new Event('scroll'));}
      window.scrollTo(0,document.documentElement.scrollHeight);
      window.dispatchEvent(new Event('scroll'));
    })()"""
}
