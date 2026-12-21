(() => {
    const pictures = document.querySelectorAll('.wizard-picture');
    function updatePictures() {
        const dark = document.documentElement.dataset.theme === 'dark';
        for (const picture of pictures) {
            const source = picture.querySelector('source');
            if (!source) continue;
            source.media = dark ? 'all' : 'not all';
            const link = picture.parentElement;
            if (link.tagName === 'A') link.href = dark ? source.srcset : picture.querySelector('img').src;
        }
    }
    updatePictures();
    new MutationObserver(updatePictures).observe(document.documentElement, {
        attributes: true, attributeFilter: ['data-theme']
    });
})();
