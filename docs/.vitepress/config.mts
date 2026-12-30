import { defineConfig } from 'vitepress'

// base 由 CI 通过 actions/configure-pages 的 base_path 注入（BASE_PATH），
// 兼容 https://xucy10.github.io/Mili/ 与自定义域名（根路径）。
const base = process.env.BASE_PATH || '/'

export default defineConfig({
  lang: 'zh-CN',
  title: 'Mili',
  description: '基于 Folia 的高性能 Minecraft 服务端核心，面向生电服与技术服的性能优化与生态兼容',
  base,
  cleanUrls: true,
  lastUpdated: true,
  head: [['link', { rel: 'icon', href: 'https://raw.githubusercontent.com/xucy10/Mili/master/public/image/Mili/mili-logo.png' }]],
  themeConfig: {
    logo: 'https://raw.githubusercontent.com/xucy10/Mili/master/public/image/Mili/mili-logo.png',
    nav: [
      { text: '指南', link: '/guide/introduction' },
      { text: 'Wiki', link: '/WIKI' },
      { text: 'Carpet 兼容', link: '/carpet-compat-status' },
      { text: '贡献', link: '/CONTRIBUTING' },
    ],
    sidebar: [
      {
        text: '指南',
        items: [
          { text: '简介', link: '/guide/introduction' },
          { text: '快速开始', link: '/guide/getting-started' },
          { text: '核心特性', link: '/guide/features' },
          { text: '配置系统', link: '/guide/configuration' },
        ],
      },
      {
        text: '参考文档',
        items: [
          { text: 'Mili Wiki', link: '/WIKI' },
          { text: '生电行为契约 (TSM / TechMC)', link: '/FARM_TOGGLES' },
          { text: '架构重构方案与进度', link: '/ARCHITECTURE_REFACTOR_PLAN' },
          { text: 'Carpet / 协议兼容状态', link: '/carpet-compat-status' },
        ],
      },
      {
        text: '参与开发',
        items: [
          { text: '贡献指南', link: '/CONTRIBUTING' },
          { text: 'Contributing (EN)', link: '/CONTRIBUTING_EN' },
        ],
      },
    ],
    socialLinks: [{ icon: 'github', link: 'https://github.com/xucy10/Mili' }],
    search: {
      provider: 'local',
      options: {
        translations: {
          button: { buttonText: '搜索文档', buttonAriaLabel: '搜索文档' },
          modal: {
            noResultsText: '无法找到相关结果',
            resetButtonTitle: '清除查询条件',
            footer: { selectText: '选择', navigateText: '切换', closeText: '关闭' },
          },
        },
      },
    },
    outline: { label: '本页目录', level: [2, 3] },
    docFooter: { prev: '上一页', next: '下一页' },
    lastUpdated: { text: '最后更新于' },
    darkModeSwitchLabel: '外观',
    lightModeSwitchTitle: '切换到浅色模式',
    darkModeSwitchTitle: '切换到深色模式',
    sidebarMenuLabel: '菜单',
    returnToTopLabel: '回到顶部',
    footer: {
      message: '基于 GPL-3.0 许可证发布',
      copyright: 'Mili（米粒）— 基于 Folia 的 Minecraft 服务端核心',
    },
  },
})
