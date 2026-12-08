<template>
  <modals-modal v-model="show" @input="modalInput" :width="200" height="100%">
    <template #outer>
      <div class="absolute top-8 left-4 z-40">
        <p class="text-white text-2xl truncate">{{ $strings.LabelPlaybackSpeed }}</p>
      </div>
    </template>

    <div class="w-full h-full overflow-hidden absolute top-0 left-0 flex items-center justify-center">
      <div class="w-full overflow-x-hidden overflow-y-auto bg-primary rounded-lg border border-border" style="max-height: 75%" @click.stop>
        <ul class="w-full" role="listbox" aria-labelledby="listbox-label">
          <template v-for="rate in rates">
            <li :key="rate" class="text-fg select-none relative py-4" :class="rate === selected ? 'bg-bg-hover/50' : ''" role="option" @click="editing ? null : clickedOption(rate)">
              <div class="flex items-center justify-center">
                <span class="font-normal block truncate text-lg">{{ rate }}x</span>
                <button v-if="editing && rates.length > 1" class="absolute right-3 w-8 h-8 flex items-center justify-center text-error" :aria-label="$strings.ButtonRemove" @click.stop="removeRate(rate)">
                  <span class="material-symbols text-xl">close</span>
                </button>
              </div>
            </li>
          </template>
        </ul>
        <div class="flex items-center justify-center py-3 border-t border-fg/10">
          <button :disabled="!canDecrement" @click="decrement" class="icon-num-btn w-8 h-8 text-fg-muted rounded border border-border flex items-center justify-center">
            <span class="material-symbols">remove</span>
          </button>
          <div class="w-24 text-center">
            <p class="text-xl">{{ playbackRate }}<span class="text-lg">⨯</span></p>
          </div>
          <button :disabled="!canIncrement" @click="increment" class="icon-num-btn w-8 h-8 text-fg-muted rounded border border-border flex items-center justify-center">
            <span class="material-symbols">add</span>
          </button>
        </div>
        <div class="flex flex-col items-center pb-3 text-sm">
          <button v-if="!editing" class="text-fg-muted underline py-1" @click.stop="editing = true">{{ $strings.ButtonEditSpeeds }}</button>
          <template v-else>
            <button class="py-1 font-semibold" :class="hasRate(playbackRate) ? 'text-fg-muted' : 'text-success'" :disabled="hasRate(playbackRate)" @click.stop="addRate(playbackRate)">{{ $getString('ButtonAddSpeed', [playbackRate]) }}</button>
            <button class="text-fg-muted py-1" @click.stop="resetRates">{{ $strings.ButtonResetSpeeds }}</button>
            <button class="py-1 font-semibold" @click.stop="editing = false">{{ $strings.ButtonDone }}</button>
          </template>
        </div>
      </div>
    </div>
  </modals-modal>
</template>

<script>
const DEFAULT_RATES = [0.5, 1, 1.2, 1.5, 1.7, 2, 3]

export default {
  props: {
    value: Boolean,
    playbackRate: Number
  },
  data() {
    return {
      currentPlaybackRate: 0,
      rates: [...DEFAULT_RATES],
      editing: false,
      MIN_SPEED: 0.5,
      MAX_SPEED: 10
    }
  },
  watch: {
    show(newVal) {
      if (newVal) {
        this.currentPlaybackRate = this.selected
        this.loadRates()
      } else {
        this.editing = false
      }
    }
  },
  computed: {
    show: {
      get() {
        return this.value
      },
      set(val) {
        this.$emit('input', val)
      }
    },
    selected: {
      get() {
        return this.playbackRate
      },
      set(val) {
        this.$emit('update:playbackRate', val)
      }
    },
    canIncrement() {
      return this.playbackRate + 0.1 <= this.MAX_SPEED
    },
    canDecrement() {
      return this.playbackRate - 0.1 >= this.MIN_SPEED
    }
  },
  methods: {
    increment() {
      if (this.selected + 0.1 > this.MAX_SPEED) return
      var newPlaybackRate = this.selected + 0.1
      this.selected = Number(newPlaybackRate.toFixed(1))
    },
    decrement() {
      if (this.selected - 0.1 < this.MIN_SPEED) return
      var newPlaybackRate = this.selected - 0.1
      this.selected = Number(newPlaybackRate.toFixed(1))
    },
    /** The list is kept on this device (edited with Edit speeds), so each phone can have its own. */
    async loadRates() {
      const saved = await this.$localStore.getPlaybackRates()
      this.rates = saved ? saved : [...DEFAULT_RATES]
    },
    saveRates() {
      const isDefault = this.rates.length === DEFAULT_RATES.length && this.rates.every((r, i) => r === DEFAULT_RATES[i])
      this.$localStore.setPlaybackRates(isDefault ? null : this.rates)
    },
    hasRate(rate) {
      return this.rates.some((r) => Math.abs(r - rate) < 0.001)
    },
    addRate(rate) {
      const value = Number(Number(rate).toFixed(2))
      if (!(value > 0) || this.hasRate(value)) return
      this.rates = [...this.rates, value].sort((a, b) => a - b)
      this.saveRates()
    },
    removeRate(rate) {
      if (this.rates.length <= 1) return
      this.rates = this.rates.filter((r) => r !== rate)
      this.saveRates()
    },
    resetRates() {
      this.rates = [...DEFAULT_RATES]
      this.saveRates()
    },
    modalInput(val) {
      if (!val) {
        if (this.currentPlaybackRate !== this.selected) {
          this.$emit('change', this.selected)
        }
      }
    },
    clickedOption(rate) {
      this.selected = Number(rate)
      this.show = false
      this.$emit('change', Number(rate))
    }
  },
  mounted() {}
}
</script>

<style>
button.icon-num-btn:disabled {
  cursor: not-allowed;
}
button.icon-num-btn:disabled::before {
  background-color: rgba(0, 0, 0, 0.2);
}
button.icon-num-btn:disabled span {
  color: #777;
}
</style>
