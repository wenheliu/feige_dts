<template>
  <footer class="app-footer">
    <span>{{ title }} {{ version }}</span>
  </footer>
</template>

<script>
import defaultSettings from '@/settings'

export default {
  name: 'AppFooter',
  data() {
    return {
      title: defaultSettings.title,
      version: defaultSettings.version
    }
  }
}
</script>

<style lang="scss" scoped>
.app-footer {
  height: 28px;
  line-height: 28px;
  text-align: center;
  font-size: 12px;
  color: #999;
  background: #fff;
}
</style>
