const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const test = require('node:test');
const vm = require('node:vm');

const file = path.resolve(__dirname, '../../../main/java/com/upcpocket/app/ui/learning/ZhihuishuPages.kt');
const source = fs.readFileSync(file, 'utf8').split('val observe = """')[1].split('""".trimIndent()')[0];
const center = 'https://hike-teaching-center.polymas.com/custom-stu-hike/agent-course-hike/ai-course-center';
const catalog = 'https://cloudapi.polymas.com/student-course/student/index/queryStudentCourse';
const student = 'https://studentexam-api.zhihuishu.com/studentExam/gateway/t/v1/student/';
const taurus = 'https://taurusexam-api.zhihuishu.com/taurusExam/gateway/t/v1/';

function webPage(url) {
    class MockXHR {
        open() {}
        addEventListener(_, fn) { this.load = fn; }
    }
    const env = { XMLHttpRequest: MockXHR, URL, location: new URL(url) };
    env.top = env.window = env;
    vm.runInNewContext(source, env);
    return {
        send(url, body, status = 200) {
            const request = new MockXHR();
            request.open('POST',url);
            request.status = status;
            request.responseURL = url;
            request.responseType = 'json';
            request.response = body;
            request.load?.();
        },
        snapshot: () => JSON.parse(env.pocketPendingTasks()),
    };
}

test('authenticated catalog counts supported and unsupported courses across pages', () => {
    const page = webPage(center);
    page.send(catalog, {code:401,data:{list:[],total:0}});
    assert.equal(page.snapshot().total,null);
    page.send(catalog, {code:200,data:{list:[{courseType:'shareCourse',recruitId:'17',courseId:'2',courseName:'测试课程甲'}],total:3}});
    page.send(catalog, {code:200,data:{list:[
        {courseType:'aiFlippedCourse',courseId:'course_b',courseName:'测试课程乙'},
        {courseType:'other',courseId:'c',courseName:'测试课程丙'}],total:3}});
    assert.deepEqual(page.snapshot().courses.map(c => [c.id,c.activity]),[['17',false],['course_b',true]]);
    assert.equal(page.snapshot().seen,3);
    assert.equal(page.snapshot().other,1);
});

test('shared pending list waits for the final assignment page and a required makeup exam', () => {
    const page = webPage('https://onlineexamh5new.zhihuishu.com/stuExamWeb.html#/webExamList?eid=17');
    page.send(student+'getStudentHomework',{status:200,rt:{studentHomeworkList:[{examId:11,examName:'练习',endDate:'2026-12-01 20:00:00'}],next:1}});
    page.send(taurus+'exam/getExamType',{status:200,rt:2});
    page.send(taurus+'student/getStudentRoomExam',{status:200,rt:null});
    page.send(taurus+'student/hasMakeupExam',{status:200,rt:1});
    assert.deepEqual([page.snapshot().homework,page.snapshot().examination],[false,false]);
    page.send(taurus+'student/getStudentFinalExam',{status:200,rt:[{examId:7,examName:'补考'}]});
    page.send(student+'getStudentHomework',{status:200,rt:{studentHomeworkList:[],next:-1}});
    assert.deepEqual([page.snapshot().homework,page.snapshot().examination],[true,true]);
    assert.deepEqual(page.snapshot().items.map(x=>x.exam),[false,true]);
});

test('other origins, exam detail routes and failed results cannot produce an empty success', () => {
    for(const target of ['https://other.example/stuExamWeb.html#/webExamList','https://onlineexamh5new.zhihuishu.com/stuExamWeb.html#/webExamList/doexamination']) {
        const page=webPage(target);
        page.send(student+'getStudentHomework',{status:200,rt:{studentHomeworkList:[],next:-1}});
        assert.equal(page.snapshot().homework,false);
    }
});

test('school course task list filters completed work and accepts reopened exams', () => {
    const page=webPage('https://hike-teaching-center.polymas.com/custom-agent-course-full/course_b/stu/task');
    page.send('https://cloudapi.polymas.com/student-course/activityTask/list',{code:200,data:{totalCount:3,activityTaskList:[
        {type:5,activityTaskId:'a1',courseId:'course_b',isCompleted:true,title:'已提交'},
        {type:4,activityTaskId:'a2',courseId:'course_b',isCompleted:true,isRedo:true,title:'重考'},
        {type:6,activityTaskId:'a3',courseId:'course_b',isCompleted:false,title:'小组作业'},
    ]}});
    assert.deepEqual(page.snapshot().items.map(x=>x.title),['重考','小组作业']);
    assert.equal(page.snapshot().examination,true);
});

test('an incomplete activity page or a task for another course cannot replace the previous scope', () => {
    const page=webPage('https://hike-teaching-center.polymas.com/custom-agent-course-full/course_b/stu/task');
    const endpoint='https://cloudapi.polymas.com/student-course/activityTask/list';
    page.send(endpoint,{code:200,data:{totalCount:2,activityTaskList:[
        {type:4,activityTaskId:'a1',courseId:'course_b',isCompleted:false,title:'期中考试'},
    ]}});
    assert.equal(page.snapshot().examination,false);
    page.send(endpoint,{code:200,data:{totalCount:2,activityTaskList:[
        {type:5,activityTaskId:'a2',courseId:'different',isCompleted:false,title:'不同课程'},
    ]}});
    assert.equal(page.snapshot().invalid,true);
    assert.deepEqual(page.snapshot().items.map(x=>x.title),['期中考试']);
});
