export let notificationTypeList = [
    {
        name: 'TELEGRAM',
        label: 'TG通知'
    },
    {
        name: 'MAIL',
        label: '邮箱通知'
    },
    {
        name: 'SERVER_CHAN',
        label: 'Server酱'
    },
    {
        name: "BARK",
        label: "Bark通知"
    },
    {
        name: "ASTRBOT",
        label: "AstrBot"
    },
    {
        name: 'SYSTEM',
        label: '系统通知'
    },
    {
        name: 'WEB_HOOK',
        label: 'WebHook'
    },
    {
        name: 'EMBY_REFRESH',
        label: 'Emby媒体库刷新'
    },
    {
        name: 'SHELL',
        label: '执行外部程序'
    },
    {
        name: 'FILE_MOVE',
        label: '文件移动'
    },
    {
        name: 'OPEN_LIST_UPLOAD',
        label: 'OpenList上传'
    },
    {
        name: 'NTFY',
        label: 'ntfy'
    },
    {
        name: 'GOTIFY',
        label: 'Gotify'
    },
    {
        name: 'PUSH_DEER',
        label: 'PushDeer'
    },
    {
        name: 'FEISHU',
        label: '飞书'
    },
    {
        name: 'DING_TALK',
        label: '钉钉'
    },
    {
        name: 'WE_COM',
        label: '企业微信'
    },
    {
        name: 'PLUGIN',
        label: '插件通知'
    }
]

export let getLabel = (name) => {
    return notificationTypeList.find(item => item.name === name)?.label ?? '已移除的通知类型';
}
